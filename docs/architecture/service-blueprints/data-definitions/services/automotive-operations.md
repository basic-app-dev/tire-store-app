# Physical Data Architecture Specification: `automotive-operations`

> **Service Identity**: `automotive-operations` (Port 8091)
> **Status**: AUTHORITATIVE IMPLEMENTATION SPECIFICATION (Phase 2F-C)
> **Primary Storage**: PostgreSQL (orders, line items, checkout sagas, work orders, quotes, outbox) + Redis (active carts)
> **Logical Database**: `automotive_operations_db` | **Database Schema**: `automotive_operations`
> **Flyway & Role Ownership (`OPS-01`)**: `spring.flyway.schemas=automotive_operations`, `spring.flyway.default-schema=automotive_operations`; migration role `automotive_operations_migrator` (DDL on `automotive_operations` only), runtime role `automotive_operations_app` (DML only, zero cross-DB/schema grants).
> **Owned Modules**: Cart & Checkout Module, Order & Commercial Fulfillment Module, Work Order & Workshop Execution Module

---

## 1. Entity-Relationship Model (Mermaid ERD)

```mermaid
erDiagram
    ORDER_RECORD ||--|{ ORDER_LINE_ITEM : contains
    ORDER_RECORD ||--o{ ORDER_SERVICE_PRODUCT_ALLOCATION : associates
    ORDER_RECORD ||--o{ ORDER_PICKUP_HANDOVER : authorizes
    ORDER_RECORD ||--o| CHECKOUT_SAGA_INSTANCE : orchestrates
    CHECKOUT_SAGA_INSTANCE ||--|{ CHECKOUT_SAGA_STEP : tracks
    ORDER_RECORD ||--o{ WORK_ORDER : initiates
    WORK_ORDER ||--|{ WORK_ORDER_SERVICE : includes
    ORDER_RECORD ||--|| PAYMENT_RECORD : charges
    ORDER_RECORD ||--o| ORDER_INVOICE : bills
    PAYMENT_RECORD ||--o{ PAYMENT_OPERATION : executes
    PAYMENT_RECORD ||--o{ PAYMENT_REFUND : refunds

    ORDER_RECORD {
        uuid id PK
        varchar order_number UK
        uuid customer_id
        uuid store_id
        jsonb selected_vehicle_snapshot
        varchar status
        integer total_amount_cents
        char currency
        timestamptz created_at
    }

    ORDER_LINE_ITEM {
        uuid id PK
        uuid order_id FK
        uuid store_id
        varchar item_type
        uuid physical_product_id
        uuid service_id
        integer quantity
        integer unit_price_cents
        varchar booking_status
    }

    WORK_ORDER {
        uuid id PK
        varchar ticket_number UK
        uuid order_id
        uuid appointment_id
        uuid store_id
        varchar vehicle_vin
        varchar status
        uuid assigned_technician_id
        timestamptz created_at
    }

    WORK_ORDER_TASK {
        uuid id PK
        uuid work_order_id FK
        varchar task_name
        varchar status
        integer sequence
    }
```

---

## 2. PostgreSQL Relational DDL Specifications (`NOT EXECUTED`)

> **DDL Execution Order (`CHK-01`, `CHK-03`)**: Tables are ordered topologically so all foreign keys execute cleanly in a fresh PostgreSQL schema: `checkout_attempt` $\to$ `orders` $\to$ `order_items` $\to$ `service_entitlements` $\to$ `checkout_saga_instance` $\to$ `checkout_saga_step` $\to$ `payment_records` $\to$ `payment_operations` $\to$ `payment_webhook_events` $\to$ `order_invoices` $\to$ `payment_refunds`.

### 2.1 Table: `checkout_attempt` (`P6-DEC-03`, `P6-DEC-04`, `P6-DEC-05`, `CHK-02`–`CHK-05`)

```sql
CREATE TABLE automotive_operations.checkout_attempt (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    cart_id UUID NOT NULL,
    cart_version INTEGER NOT NULL,
    customer_id UUID NOT NULL, -- Derived strictly from verified JWT sub (CHK-26: no guest checkout in V1)
    store_id UUID NOT NULL,    -- Single selected store per checkout (P5-DEC-02)
    selected_vehicle_snapshot JSONB NULL CHECK (selected_vehicle_snapshot IS NULL OR jsonb_typeof(selected_vehicle_snapshot) = 'object'),
    idempotency_key UUID NOT NULL,
    canonical_request_hash CHAR(64) NOT NULL, -- SHA-256 of normalized cart/store/vehicle/slot/material/price/tax/fee claim (CHK-05)
    immutable_checkout_snapshot JSONB NOT NULL CHECK (jsonb_typeof(immutable_checkout_snapshot) = 'object'),
    checkout_fencing_token UUID NOT NULL DEFAULT gen_random_uuid(),
    locked_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
    reservation_group_id UUID NULL, -- Opaque reference to automotive_product.stock_reservation_group(id)
    bay_reservation_id UUID NULL,   -- Opaque reference to store_management.bay_schedule_entries(id)
    payment_intent_id VARCHAR(128) NULL,
    status VARCHAR(32) NOT NULL,
    failure_code VARCHAR(64) NULL,  -- e.g., INSUFFICIENT_STOCK, BAY_SLOT_UNAVAILABLE, PAYMENT_DECLINED (CHK-17)
    expires_at TIMESTAMPTZ NOT NULL, -- Authoritative 10-minute deadline shared across stock & bay holds (P6-DEC-04, INV-11)
    cart_cleaned_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_checkout_attempt_status CHECK (status IN (
        'INITIATED', 'HOLDING_RESOURCES', 'RESOURCES_HELD', 'PAYMENT_PENDING',
        'CONFIRMING_RESOURCES', 'CAPTURE_PENDING', 'COMPLETED',
        'FAILED', 'CANCELLED', 'EXPIRED_UNAUTHORIZED', 'RECOVERY_REQUIRED'
    ))
);

CREATE UNIQUE INDEX idx_uk_checkout_idempotency_global
ON automotive_operations.checkout_attempt (customer_id, idempotency_key);

-- One active unified checkout per customer covering ALL unresolved states (CHK-04)
CREATE UNIQUE INDEX idx_uk_active_checkout_customer
ON automotive_operations.checkout_attempt (customer_id)
WHERE status IN (
    'INITIATED', 'HOLDING_RESOURCES', 'RESOURCES_HELD',
    'PAYMENT_PENDING', 'CONFIRMING_RESOURCES', 'CAPTURE_PENDING', 'RECOVERY_REQUIRED'
);

CREATE UNIQUE INDEX idx_uk_payment_intent_active
ON automotive_operations.checkout_attempt (payment_intent_id)
WHERE payment_intent_id IS NOT NULL;
```

### 2.2 Tables: `orders`, `order_items` & `service_entitlements` (`CHK-01`, `CHK-03`, `CHK-14`, `CHK-15`)

```sql
CREATE TABLE automotive_operations.orders (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_number VARCHAR(32) NOT NULL UNIQUE,
    checkout_attempt_id UUID NOT NULL UNIQUE REFERENCES automotive_operations.checkout_attempt(id) ON DELETE RESTRICT, -- 1:1 order-to-checkout claim (CHK-03, P6-DEC-05)
    customer_id UUID NOT NULL,
    store_id UUID NOT NULL, -- Single selected store per order (P5-DEC-02)
    cart_id UUID NOT NULL,
    cart_version INTEGER NOT NULL,
    customer_garage_vehicle_id UUID NULL,
    selected_vehicle_snapshot JSONB NULL CHECK (selected_vehicle_snapshot IS NULL OR jsonb_typeof(selected_vehicle_snapshot) = 'object'),
    billing_contact_snapshot JSONB NOT NULL CHECK (jsonb_typeof(billing_contact_snapshot) = 'object'),
    status VARCHAR(32) NOT NULL,
    subtotal_cents INTEGER NOT NULL CHECK (subtotal_cents >= 0),
    discount_cents INTEGER NOT NULL DEFAULT 0 CHECK (discount_cents >= 0),
    tax_cents INTEGER NOT NULL CHECK (tax_cents >= 0),
    fee_cents INTEGER NOT NULL DEFAULT 0 CHECK (fee_cents >= 0),
    total_amount_cents INTEGER NOT NULL CHECK (total_amount_cents >= 0),
    currency CHAR(3) NOT NULL DEFAULT 'USD',
    customer_email VARCHAR(255) NOT NULL,
    pickup_pin_hash VARCHAR(64) NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    version INTEGER NOT NULL DEFAULT 1,
    CONSTRAINT chk_order_total_arithmetic CHECK (total_amount_cents = subtotal_cents - discount_cents + tax_cents + fee_cents),
    CONSTRAINT uq_orders_id_checkout UNIQUE (id, checkout_attempt_id), -- Composite key enforced by payment_records / order_invoices / payment_refunds
    CONSTRAINT chk_order_status CHECK (status IN (
        'DRAFT', 'PENDING_PAYMENT', 'PAID', 'PROCESSING',
        'PARTIALLY_FULFILLED', 'FULFILLED', 'CANCELLED', 'REFUNDED'
    ))
);

CREATE INDEX idx_orders_customer ON automotive_operations.orders (customer_id, created_at DESC);
CREATE INDEX idx_orders_store_status ON automotive_operations.orders (store_id, status, created_at DESC);

CREATE TABLE automotive_operations.order_items (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    store_id UUID NOT NULL,
    item_type VARCHAR(24) NOT NULL CHECK (item_type IN ('PHYSICAL_PRODUCT', 'SERVICE')),
    physical_product_id UUID NULL,
    service_id UUID NULL,
    sku_code VARCHAR(64) NULL,
    service_code VARCHAR(64) NULL,
    description VARCHAR(255) NOT NULL,
    material_plan_type VARCHAR(36) NOT NULL DEFAULT 'NONE' CHECK (material_plan_type IN (
        'NONE', 'CUSTOMER_PURCHASED_FOR_SERVICE', 'INCLUDED_IN_SERVICE_PRICE', 'SEPARATELY_CHARGED_MATERIAL'
    )), -- Active V1 uses NONE or CUSTOMER_PURCHASED_FOR_SERVICE only (P8-DEC-03)
    parent_service_order_item_id UUID NULL REFERENCES automotive_operations.order_items(id) ON DELETE RESTRICT,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    fulfilled_quantity INTEGER NOT NULL DEFAULT 0 CHECK (fulfilled_quantity >= 0),
    shipped_quantity INTEGER NOT NULL DEFAULT 0 CHECK (shipped_quantity >= 0),
    delivered_quantity INTEGER NOT NULL DEFAULT 0 CHECK (delivered_quantity >= 0),
    cancelled_quantity INTEGER NOT NULL DEFAULT 0 CHECK (cancelled_quantity >= 0),
    unit_price_cents INTEGER NOT NULL CHECK (unit_price_cents >= 0),
    discount_cents INTEGER NOT NULL DEFAULT 0 CHECK (discount_cents >= 0),
    tax_cents INTEGER NOT NULL DEFAULT 0 CHECK (tax_cents >= 0),
    total_price_cents INTEGER NOT NULL CHECK (total_price_cents >= 0),
    booking_status VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    CONSTRAINT uq_order_item_id_order UNIQUE (id, order_id),
    CONSTRAINT chk_order_item_fulfillment_bounds CHECK (
        fulfilled_quantity + cancelled_quantity <= quantity
        AND delivered_quantity <= shipped_quantity
    ),
    CONSTRAINT chk_item_typed_reference CHECK (
        (item_type = 'PHYSICAL_PRODUCT' AND physical_product_id IS NOT NULL AND service_id IS NULL)
        OR
        (item_type = 'SERVICE' AND service_id IS NOT NULL AND physical_product_id IS NULL)
    ),
    CONSTRAINT chk_item_booking_status CHECK (booking_status IN (
        'NOT_APPLICABLE', 'ENTITLED_UNSCHEDULED', 'SCHEDULED', 'COMPLETED'
    ))
);

CREATE INDEX idx_order_items_order ON automotive_operations.order_items (order_id);

-- Created AFTER order_items so FK resolves cleanly (CHK-01); 1 row per purchased service unit (P7-DEC-01, APT-08)
CREATE TABLE automotive_operations.service_entitlements (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    order_item_id UUID NOT NULL REFERENCES automotive_operations.order_items(id) ON DELETE RESTRICT,
    unit_sequence INTEGER NOT NULL CHECK (unit_sequence >= 1),
    customer_id UUID NOT NULL,
    store_id UUID NOT NULL, -- Non-transferable between stores, vehicles, or accounts in V1 (P7-DEC-02)
    service_id UUID NOT NULL,
    service_code VARCHAR(64) NOT NULL,
    selected_vehicle_snapshot JSONB NOT NULL CHECK (jsonb_typeof(selected_vehicle_snapshot) = 'object'),
    redemption_token_hash CHAR(64) NULL UNIQUE, -- Hashed if support/lookup token used; never bearer-only without JWT ownership (APT-09)
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING_PAYMENT',
    active_attempt_id UUID NULL,
    fencing_generation BIGINT NOT NULL DEFAULT 1, -- Monotonically allocated by automotive-operations only (APT-01)
    lease_expires_at TIMESTAMPTZ NULL,
    current_appointment_id UUID NULL,
    scheduled_operation_id UUID NULL,
    work_order_service_id UUID NULL, -- FK fk_entitlement_wo_service added after work_order_services is created (§2.4)
    expires_at TIMESTAMPTZ NULL, -- NULL in V1: no automatic expiration of paid unused entitlements (P7-DEC-02)
    issued_at TIMESTAMPTZ NULL,
    redeemed_at TIMESTAMPTZ NULL,
    cancelled_at TIMESTAMPTZ NULL,
    cancellation_refund_id UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    version INTEGER NOT NULL DEFAULT 1,
    CONSTRAINT uq_entitlement_order_item_unit UNIQUE (order_item_id, unit_sequence),
    CONSTRAINT chk_entitlement_status CHECK (status IN (
        'PENDING_PAYMENT', 'AVAILABLE', 'SCHEDULING', 'SCHEDULED',
        'IN_PROGRESS', 'REDEEMED', 'CANCELLED', 'RECOVERY_REQUIRED'
    )),
    CONSTRAINT chk_entitlement_redeemed_once CHECK (
        status <> 'REDEEMED' OR (redeemed_at IS NOT NULL AND work_order_service_id IS NOT NULL)
    )
);

CREATE INDEX idx_entitlement_customer ON automotive_operations.service_entitlements (customer_id, status);
CREATE INDEX idx_entitlement_appt ON automotive_operations.service_entitlements (current_appointment_id) WHERE current_appointment_id IS NOT NULL;

-- Durable scheduling attempts owned by automotive-operations (P7-DEC-02, P7-DEC-07, APT-02)
CREATE TABLE automotive_operations.entitlement_scheduling_attempts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id UUID NOT NULL,
    store_id UUID NOT NULL,
    idempotency_key UUID NOT NULL,
    canonical_request_hash CHAR(64) NOT NULL,
    operation_id UUID NOT NULL UNIQUE,
    entitlement_ids JSONB NOT NULL CHECK (jsonb_typeof(entitlement_ids) = 'array'),
    fencing_generation BIGINT NOT NULL,
    lease_expires_at TIMESTAMPTZ NOT NULL,
    appointment_id UUID NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'INITIATED',
    last_error TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_sched_attempt_idemp UNIQUE (customer_id, idempotency_key),
    CONSTRAINT chk_sched_attempt_status CHECK (status IN (
        'INITIATED', 'CLAIMED', 'BOOKING_PENDING', 'BOOKED',
        'FAILED', 'RECOVERY_REQUIRED', 'CANCELLED'
    ))
);

CREATE INDEX idx_sched_attempt_recovery ON automotive_operations.entitlement_scheduling_attempts (status, lease_expires_at)
WHERE status IN ('CLAIMED', 'BOOKING_PENDING', 'RECOVERY_REQUIRED');
```

### 2.3 Tables: `checkout_saga_instance` & `checkout_saga_step` (`P6-DEC-02`, `CHK-03`, `CHK-06`, `CHK-12`, `CHK-13`)

```sql
CREATE TABLE automotive_operations.checkout_saga_instance (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    checkout_attempt_id UUID NOT NULL UNIQUE REFERENCES automotive_operations.checkout_attempt(id) ON DELETE RESTRICT,
    order_id UUID NOT NULL UNIQUE REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    customer_id UUID NOT NULL,
    current_step VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    idempotency_key UUID NOT NULL UNIQUE,
    fencing_token BIGINT NOT NULL DEFAULT 1,
    expires_at TIMESTAMPTZ NOT NULL,
    stock_reservation_group_id UUID NULL,
    bay_reservation_id UUID NULL,
    payment_record_id UUID NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at TIMESTAMPTZ NULL,
    last_error TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_saga_status CHECK (status IN (
        'IN_PROGRESS', 'COMPENSATING', 'RECOVERY_REQUIRED', 'COMPLETED', 'FAILED', 'COMPENSATED'
    ))
);

CREATE INDEX idx_saga_recovery ON automotive_operations.checkout_saga_instance (status, next_retry_at, updated_at)
WHERE status IN ('IN_PROGRESS', 'COMPENSATING', 'RECOVERY_REQUIRED');

-- Persists step intent BEFORE calling any remote participant (P6-DEC-02, CHK-06, CHK-11, CHK-12)
CREATE TABLE automotive_operations.checkout_saga_step (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    saga_id UUID NOT NULL REFERENCES automotive_operations.checkout_saga_instance(id) ON DELETE RESTRICT,
    step_name VARCHAR(64) NOT NULL,
    participant VARCHAR(32) NOT NULL CHECK (participant IN ('AUTOMOTIVE_PRODUCT', 'STORE_MANAGEMENT', 'STRIPE', 'REDIS_CART')),
    operation_id UUID NOT NULL UNIQUE,
    request_hash CHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    external_reference VARCHAR(128) NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at TIMESTAMPTZ NULL,
    last_error TEXT NULL,
    compensation_status VARCHAR(32) NOT NULL DEFAULT 'NOT_REQUIRED',
    completed_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_saga_step_name UNIQUE (saga_id, step_name),
    CONSTRAINT chk_saga_step_status CHECK (status IN (
        'INTENT_PERSISTED', 'PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN',
        'COMPENSATION_PENDING', 'COMPENSATED', 'COMPENSATION_FAILED'
    )),
    CONSTRAINT chk_saga_comp_status CHECK (compensation_status IN (
        'NOT_REQUIRED', 'REQUIRED', 'PENDING', 'COMPENSATED', 'MANUAL_INTERVENTION_REQUIRED'
    ))
);
```

### 2.3B Financial Tables: `payment_records`, `payment_operations`, `payment_webhook_events`, `order_invoices`, `payment_refunds` (`P6-DEC-05`–`P6-DEC-07`, `CHK-07`, `CHK-08`, `CHK-14`, `CHK-15`, `CHK-18`, `CHK-19`)

```sql
CREATE TABLE automotive_operations.payment_records (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL UNIQUE,
    checkout_attempt_id UUID NOT NULL UNIQUE,
    customer_id UUID NOT NULL,
    payment_method_type VARCHAR(32) NOT NULL CHECK (payment_method_type IN ('CARD', 'APPLE_PAY', 'GOOGLE_PAY')), -- Manual-capture capable in V1 (P6-DEC-01)
    stripe_payment_intent_id VARCHAR(128) NULL UNIQUE,
    currency CHAR(3) NOT NULL DEFAULT 'USD',
    authorized_amount_cents INTEGER NOT NULL DEFAULT 0 CHECK (authorized_amount_cents >= 0),
    captured_amount_cents INTEGER NOT NULL DEFAULT 0 CHECK (captured_amount_cents >= 0),
    pending_refund_cents INTEGER NOT NULL DEFAULT 0 CHECK (pending_refund_cents >= 0),
    refunded_amount_cents INTEGER NOT NULL DEFAULT 0 CHECK (refunded_amount_cents >= 0),
    status VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED',
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_payment_order_checkout FOREIGN KEY (order_id, checkout_attempt_id)
        REFERENCES automotive_operations.orders(id, checkout_attempt_id) ON DELETE RESTRICT,
    CONSTRAINT uq_payment_id_order_checkout UNIQUE (id, order_id, checkout_attempt_id),
    CONSTRAINT chk_payment_amounts CHECK (
        captured_amount_cents <= authorized_amount_cents
        AND refunded_amount_cents + pending_refund_cents <= captured_amount_cents
    ),
    CONSTRAINT chk_payment_record_status CHECK (status IN (
        'NOT_STARTED', 'AUTHORIZATION_PENDING', 'REQUIRES_ACTION', 'AUTHORIZED',
        'AUTHORIZATION_DECLINED', 'CAPTURE_PENDING', 'CAPTURED', 'CAPTURE_UNCERTAIN',
        'VOID_PENDING', 'VOIDED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'MANUAL_RECONCILIATION_REQUIRED'
    ))
);

CREATE TABLE automotive_operations.payment_operations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_record_id UUID NOT NULL REFERENCES automotive_operations.payment_records(id) ON DELETE RESTRICT,
    operation_id UUID NOT NULL UNIQUE,
    stripe_idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    operation_type VARCHAR(24) NOT NULL CHECK (operation_type IN ('CREATE_INTENT', 'AUTHORIZE', 'CAPTURE', 'VOID', 'REFUND')),
    amount_cents INTEGER NOT NULL CHECK (amount_cents >= 0),
    status VARCHAR(40) NOT NULL,
    stripe_object_id VARCHAR(128) NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at TIMESTAMPTZ NULL,
    last_error TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_payment_op_status CHECK (status IN (
        'INTENT_PERSISTED', 'PENDING', 'SUCCEEDED', 'FAILED',
        'CAPTURE_UNCERTAIN', 'REFUND_UNCERTAIN', 'MANUAL_RECONCILIATION_REQUIRED'
    ))
);

CREATE INDEX idx_payment_ops_reconcile ON automotive_operations.payment_operations (status, next_retry_at)
WHERE status IN ('INTENT_PERSISTED', 'PENDING', 'CAPTURE_UNCERTAIN', 'REFUND_UNCERTAIN');

-- Durable Stripe webhook deduplication, worker fencing & crash recovery (P6-DEC-07, CHK-18)
CREATE TABLE automotive_operations.payment_webhook_events (
    stripe_event_id VARCHAR(128) PRIMARY KEY,
    event_type VARCHAR(96) NOT NULL,
    stripe_payment_intent_id VARCHAR(128) NULL,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    processing_status VARCHAR(32) NOT NULL DEFAULT 'RECEIVED',
    lease_owner VARCHAR(128) NULL,
    lease_expires_at TIMESTAMPTZ NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    last_error TEXT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    processed_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_webhook_status CHECK (processing_status IN ('RECEIVED', 'PROCESSING', 'PROCESSED', 'FAILED', 'IGNORED_DUPLICATE'))
);

CREATE INDEX idx_webhook_recovery ON automotive_operations.payment_webhook_events (processing_status, lease_expires_at, received_at)
WHERE processing_status IN ('RECEIVED', 'PROCESSING', 'FAILED');

-- Immutable commercial invoice snapshot (never overwritten on refund; P6-DEC-06, CHK-14, CHK-15)
CREATE TABLE automotive_operations.order_invoices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    invoice_number VARCHAR(32) NOT NULL UNIQUE,
    order_id UUID NOT NULL UNIQUE,
    checkout_attempt_id UUID NOT NULL UNIQUE,
    payment_record_id UUID NOT NULL UNIQUE,
    billing_snapshot JSONB NOT NULL CHECK (jsonb_typeof(billing_snapshot) = 'object'),
    subtotal_cents INTEGER NOT NULL CHECK (subtotal_cents >= 0),
    discount_cents INTEGER NOT NULL DEFAULT 0 CHECK (discount_cents >= 0),
    tax_cents INTEGER NOT NULL CHECK (tax_cents >= 0),
    fee_cents INTEGER NOT NULL DEFAULT 0 CHECK (fee_cents >= 0),
    total_amount_cents INTEGER NOT NULL CHECK (total_amount_cents >= 0),
    currency CHAR(3) NOT NULL DEFAULT 'USD',
    issued_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_invoice_id_order UNIQUE (id, order_id),
    CONSTRAINT fk_invoice_payment_purchase FOREIGN KEY (payment_record_id, order_id, checkout_attempt_id)
        REFERENCES automotive_operations.payment_records(id, order_id, checkout_attempt_id) ON DELETE RESTRICT,
    CONSTRAINT chk_invoice_total_arithmetic CHECK (total_amount_cents = subtotal_cents - discount_cents + tax_cents + fee_cents)
);

-- Minimal V1 refund ledger (CHK-07 + composite purchase FK + concurrent pending_refund_cents guard + pre-invoice compensation support)
CREATE TABLE automotive_operations.payment_refunds (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL,
    checkout_attempt_id UUID NOT NULL,
    payment_record_id UUID NOT NULL,
    invoice_id UUID NULL, -- Nullable ONLY for PRE_INVOICE_COMPENSATION refunds before order confirmation/invoice issuance
    refund_scope VARCHAR(32) NOT NULL DEFAULT 'POST_INVOICE',
    saga_step_id UUID NULL REFERENCES automotive_operations.checkout_saga_step(id) ON DELETE RESTRICT,
    idempotency_key UUID NOT NULL UNIQUE,
    requested_amount_cents INTEGER NOT NULL CHECK (requested_amount_cents > 0),
    approved_amount_cents INTEGER NOT NULL CHECK (approved_amount_cents > 0 AND approved_amount_cents <= requested_amount_cents),
    stripe_refund_id VARCHAR(128) NULL UNIQUE,
    stripe_reason VARCHAR(32) NULL CHECK (stripe_reason IS NULL OR stripe_reason IN ('requested_by_customer', 'duplicate', 'fraudulent')),
    internal_reason_code VARCHAR(64) NOT NULL, -- e.g., EXPIRED_HOLD_POST_CAPTURE, SAGA_COMPENSATION, PARTIAL_CANCELLATION
    audit_notes TEXT NULL,
    status VARCHAR(40) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    reconciled_at TIMESTAMPTZ NULL,
    CONSTRAINT fk_refund_payment_purchase FOREIGN KEY (payment_record_id, order_id, checkout_attempt_id)
        REFERENCES automotive_operations.payment_records(id, order_id, checkout_attempt_id) ON DELETE RESTRICT,
    -- PostgreSQL MATCH SIMPLE composite FK: enforces (invoice_id, order_id) match whenever invoice_id IS NOT NULL, while allowing NULL for pre-invoice compensation
    CONSTRAINT fk_refund_invoice_order FOREIGN KEY (invoice_id, order_id)
        REFERENCES automotive_operations.order_invoices(id, order_id) ON DELETE RESTRICT,
    CONSTRAINT chk_refund_invoice_scope CHECK (
        (refund_scope = 'POST_INVOICE' AND invoice_id IS NOT NULL)
        OR (refund_scope = 'PRE_INVOICE_COMPENSATION' AND invoice_id IS NULL)
    ),
    CONSTRAINT chk_refund_status CHECK (status IN (
        'PENDING', 'SUCCEEDED', 'FAILED', 'REFUND_UNCERTAIN', 'MANUAL_RECONCILIATION_REQUIRED'
    ))
);

CREATE INDEX idx_refunds_order ON automotive_operations.payment_refunds (order_id, created_at DESC);
```

### 2.4 Tables: `work_orders`, `work_order_services`, `order_service_product_allocations` & `order_pickup_handovers` (`P8-DEC-01`–`P8-DEC-08`)

> **Simplified V1 Workshop Model (`P8-DEC-01`, `P8-DEC-02`, `P8-DEC-05`)**: Exactly **two** work-order execution tables (`work_orders` and `work_order_services`) exist in V1. `work_order_tasks` is **retired**. Supplemental repair quote billing (`supplemental_quotes`, `ACT-OPS-021`/`022`, `CHK-25`) and damaged-part/quarantine workflows are **`DEFERRED_BY_OWNER_V1`**.

```sql
-- Lightweight checkout/order association of purchased physical quantities to required services (P8-DEC-03, P8-DEC-06)
-- Composite FKs guarantee service and product lines belong to the exact same order_id.
CREATE TABLE automotive_operations.order_service_product_allocations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    service_order_item_id UUID NOT NULL,
    product_order_item_id UUID NOT NULL,
    allocated_quantity INTEGER NOT NULL CHECK (allocated_quantity > 0),
    fulfillment_mode VARCHAR(32) NOT NULL DEFAULT 'INSTALLATION_HANDOFF' CHECK (fulfillment_mode IN ('INSTALLATION_HANDOFF')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_service_product_alloc UNIQUE (service_order_item_id, product_order_item_id),
    CONSTRAINT fk_alloc_service_item FOREIGN KEY (service_order_item_id, order_id)
        REFERENCES automotive_operations.order_items(id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_alloc_product_item FOREIGN KEY (product_order_item_id, order_id)
        REFERENCES automotive_operations.order_items(id, order_id) ON DELETE RESTRICT
);

-- Crash-recoverable one-time pickup handover PIN authorization (CHK-21, CHK-22, P8-DEC-06)
CREATE TABLE automotive_operations.order_pickup_handovers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    pin_hmac CHAR(64) NOT NULL, -- Keyed HMAC-SHA256(server_secret, order_id || ':' || salt || ':' || pin)
    pin_salt VARCHAR(32) NOT NULL,
    attempt_count SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count >= 0 AND attempt_count <= 5),
    expires_at TIMESTAMPTZ NOT NULL, -- Short-lived 15m TTL
    used_at TIMESTAMPTZ NULL,
    handover_operation_id UUID NOT NULL UNIQUE, -- Passed to ACT-PRD-031 for idempotent stock deduction
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN (
        'ACTIVE', 'FULFILLMENT_PENDING', 'FULFILLED', 'FULFILLMENT_UNCERTAIN', 'EXPIRED', 'LOCKED'
    )),
    fulfilled_at TIMESTAMPTZ NULL,
    reconciled_at TIMESTAMPTZ NULL,
    last_error TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- One work order per vehicle visit (CHK-23, P8-DEC-01, P8-DEC-04)
CREATE TABLE automotive_operations.work_orders (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    ticket_number VARCHAR(32) NOT NULL UNIQUE,
    visit_id UUID NOT NULL UNIQUE,      -- Stable visit identity (appointment_id or walk-in UUID)
    order_id UUID NULL REFERENCES automotive_operations.orders(id) ON DELETE RESTRICT,
    appointment_id UUID NULL UNIQUE,   -- Enforces at most 1 work order per appointment (CHK-23)
    store_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    vehicle_snapshot JSONB NOT NULL CHECK (jsonb_typeof(vehicle_snapshot) = 'object'),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING', -- Derived strictly from child work_order_services
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ NULL,
    version INTEGER NOT NULL DEFAULT 1,
    CONSTRAINT chk_work_order_status CHECK (status IN (
        'PENDING', 'IN_PROGRESS', 'PARTIALLY_COMPLETED', 'COMPLETED', 'CANCELLED'
    ))
);

CREATE INDEX idx_work_orders_store_status ON automotive_operations.work_orders (store_id, status);

-- One row per purchased service unit; at most 1 currently assigned employee (P8-DEC-01, P8-DEC-02, CHK-24)
CREATE TABLE automotive_operations.work_order_services (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    work_order_id UUID NOT NULL REFERENCES automotive_operations.work_orders(id) ON DELETE RESTRICT,
    order_item_id UUID NULL REFERENCES automotive_operations.order_items(id) ON DELETE RESTRICT,
    entitlement_id UUID NULL UNIQUE REFERENCES automotive_operations.service_entitlements(id) ON DELETE RESTRICT,
    service_id UUID NOT NULL,
    service_code VARCHAR(64) NOT NULL,
    employee_id UUID NULL, -- At most 1 currently assigned employee; NULL until manager assigns
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    started_at TIMESTAMPTZ NULL,
    completed_at TIMESTAMPTZ NULL,
    completion_operation_id UUID NULL UNIQUE,
    version INTEGER NOT NULL DEFAULT 1, -- Optimistic/guarded concurrency per service (CHK-24)
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_wo_service_status CHECK (status IN ('PENDING', 'IN_PROGRESS', 'COMPLETED')),
    CONSTRAINT chk_wo_service_employee_req CHECK (status = 'PENDING' OR employee_id IS NOT NULL)
);

CREATE INDEX idx_wo_services_wo ON automotive_operations.work_order_services (work_order_id, status);
CREATE INDEX idx_wo_services_emp ON automotive_operations.work_order_services (employee_id, status) WHERE employee_id IS NOT NULL;

-- Deferred FK added after work_order_services exists (resolves circular dependency with service_entitlements)
ALTER TABLE automotive_operations.service_entitlements
    ADD CONSTRAINT fk_entitlement_wo_service
    FOREIGN KEY (work_order_service_id)
    REFERENCES automotive_operations.work_order_services(id) ON DELETE RESTRICT;
```

---

## 3. Redis Cart & Mutation Deduplication Modeling (`P4-DEC-01`, `P4-DEC-02`, `P4-DEC-06`, `P4-DEC-09`)

### 3.1 Key Schema: Authenticated Single-Store Account Cart Document (`P5-DEC-02`, `P5-DEC-03`)

- **Key Pattern**: `cart:account:{customer_id}` (one logical cart per application-owned `customer_id` UUID from `identity-access`; zero guest carts in V1).
- **Redis Type**: String (Serialized JSON), initialized atomically via Lua `SET NX` on first authenticated mutation.
- **TTL**: `604,800` seconds (7 days), refreshed on every successful mutation.
- **Mandatory Single-Store & Single-Vehicle Rules**: Top-level `store_id` is authoritative; every cart is limited to **one store**. Within `store_id`, canonical line identity is `(item_type, item_id)` (`(store_id, item_type, item_id)` in backend product/inventory calls). Physical-only carts require no `selected_vehicle`; adding the first `SERVICE` line requires setting one `selected_vehicle` shared by all service lines in the cart.
- **Value JSON Structure**:
  ```json
  {
    "cart_id": "7b8c9d0e-1f2a-3b4c-5d6e-7f8a9b0c1d2e",
    "customer_id": "u9z8y7x6-5w4v-3u2t-1s0r-q9p8o7n6m5l4",
    "store_id": "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d",
    "selected_vehicle": {
      "customer_garage_vehicle_id": "g1a2b3c4-1111-4000-8000-000000000001",
      "year": 2022,
      "make": "Toyota",
      "model": "RAV4",
      "trim": "XLE"
    },
    "version": 4,
    "currency": "USD",
    "created_at": 1732400000,
    "updated_at": 1732400500,
    "items": [
      {
        "item_type": "PHYSICAL_PRODUCT",
        "item_id": "8a3e7b1a-4d2c-4b5a-9f8e-1b2c3d4e5f6a",
        "sku_code": "MIC-DEF2-2256517",
        "title": "Michelin Defender 2 225/65R17",
        "quantity": 4,
        "advisory_unit_price_cents": 14999
      },
      {
        "item_type": "SERVICE",
        "item_id": "a1b2c3d4-0004-4000-8000-000000000004",
        "service_code": "INSTALL_4_WHEELS",
        "title": "Tire Mounting & Balancing (4-Wheel Package)",
        "quantity": 1,
        "advisory_unit_price_cents": 8000
      }
    ]
  }
  ```

### 3.2 Key Schema: Mutation Idempotency & Fenced Checkout Lock

- **Mutation Dedupe Key**: `cart:mut:{customer_id}:{mutation_id}` (Redis String JSON, TTL `86,400`s / 24h). Atomically checked and written inside the same Redis Lua script as `cart:account:{customer_id}`:
  1. If `cart:mut:{customer_id}:{mutation_id}` exists → replay persisted result without re-applying.
  2. Else check `cart:switch-lock:{customer_id}` and `cart:checkout-lock:{customer_id}` (with PostgreSQL `cart_switch_fences` / `checkout_attempt` fallback when absent), and verify `cart.version == expected_version` (if mismatch → return `409 CART_VERSION_CONFLICT` with current `version`).
  3. Apply composite-key mutation, increment `version`, refresh 7-day TTL, and persist result in `cart:mut:{customer_id}:{mutation_id}`.
- **Durable Shared Cart Coordination & Preferred-Store Switch Fence (`P11-DEC-04`, `P11-DEC-21` — Subject to Technical Holds A & B / `OPS-COORD-DESIGN-01`)**:
  - *Hold A*: PG `ao-cart-coord:{customer_id}` lock does not automatically serialize unrelated Redis `ACT-OPS-017` mutations; exact linearization points between PG ownership claims and Redis Lua mutations must be finalized in `OPS-COORD-DESIGN-01` before coordination implementation.
  - *Hold B*: Absence of Redis `cart:switch-receipt` never proves reset did not occur; if both Redis cart state and reset receipts are missing after Redis restart/eviction, recovery must reconstruct PG ownership and `cart_generation` and reconcile outstanding resets before permitting mutations.
  - `automotive_operations.cart_coordination_state` (`customer_id UUID PK`, `cart_generation BIGINT NOT NULL DEFAULT 1`, `active_owner_type VARCHAR(24) NOT NULL DEFAULT 'NONE' CHECK (active_owner_type IN ('NONE', 'STORE_SWITCH', 'CHECKOUT'))`, `active_operation_id UUID`, `fencing_token UUID`, `current_store_id UUID`, `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`): Serialized via `pg_advisory_xact_lock(hashtextextended('ao-cart-coord:' || customer_id::text, 0))` + `SELECT ... FOR UPDATE` for all switch-fence claims/aborts/releases and checkout-ownership claims/releases.
  - `automotive_operations.cart_switch_fences` (`id UUID PK DEFAULT gen_random_uuid()`, `customer_id UUID NOT NULL`, `operation_id UUID NOT NULL`, `fencing_token UUID NOT NULL`, `from_store_id UUID`, `to_store_id UUID NOT NULL`, `status VARCHAR(24) CHECK (status IN ('ACTIVE', 'RELEASED', 'ABORTED'))`, `fence_phase VARCHAR(32) NOT NULL DEFAULT 'FENCE_CLAIMED' CHECK (fence_phase IN ('FENCE_CLAIMED', 'CART_RESET_APPLIED', 'RELEASED', 'ABORTED'))`, `target_cart_generation BIGINT NOT NULL`, `cart_version_before INTEGER`, `cart_version_after INTEGER`, `cart_reset_applied_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ`, `updated_at TIMESTAMPTZ`, `UNIQUE (customer_id, operation_id)`, `CREATE UNIQUE INDEX uq_active_cart_switch_fence ON automotive_operations.cart_switch_fences (customer_id) WHERE status = 'ACTIVE'`).
  - **Durable Cart-Reset Evidence & Redis Failure Recovery**: Redis receipt `cart:switch-receipt:{customer_id}:{operation_id}` (TTL `86,400`s) + PG `fence_phase = 'CART_RESET_APPLIED'` + monotonic `cart_generation` provide idempotent, generation-fenced eventual consistency (not cross-system distributed ACID). Absence of a Redis receipt never proves reset did not occur: retries first check PG `fence_phase == 'CART_RESET_APPLIED'` (returning stored `cart_version_after` without touching Redis), and Redis Lua only resets when `cart.generation < target_cart_generation`, preventing stale retries from clearing items added under a newer `cart_generation`.
  - **Mutual Exclusion & PG Authority Across Redis Eviction/Restart**: `POST /cart/switch-store` and `POST /checkout/sessions` acquire `ao-cart-coord:{customer_id}` and claim PG `cart_coordination_state` **before** mutating Redis. `ACT-OPS-017` checks `cart:switch-lock:{customer_id}` / `cart:checkout-lock:{customer_id}` and falls back to PG `cart_coordination_state` when absent, rehydrating Redis locks and failing closed (`409`).
  - **Token-Fenced Abort & Release**: `POST /cart/switch-store/{operationId}/abort` and `DELETE /cart/switch-lock` require matching `(operation_id, fencing_token)` in both PG and Redis Lua (`409 STALE_FENCING_TOKEN` on mismatch).
- **Fenced Checkout Lock Cache (`cart:checkout-lock:{customer_id}`) & PostgreSQL Authority**:
  - `cart:checkout-lock:{customer_id}` is a **fast-path Redis cache** storing `{"checkout_attempt_id": "...", "fencing_token": "...", "snapshot_version": 6, "locked_keys": ["S1|PHYSICAL_PRODUCT|P_TIRE", "S1|SERVICE|INSTALL_4"], "expires_at": "..."}`. **PostgreSQL `checkout_attempt` (`status`, `locked_keys`, `checkout_fencing_token`, `expires_at`) is the authoritative lock source**—an expired or evicted Redis key never means checkout is finished.
  - *Concurrent Checkout Freeze*: On `POST /checkout/sessions`, an atomic Redis Lua script checks `cart.version == request.cart_version` (else `409 CART_VERSION_CONFLICT`), verifies no active checkout or switch lock exists, writes `cart:checkout-lock:{customer_id}` (bounded cache TTL `900s` so the fast-path cache outlives the 10m hold while `CONFIRMING_RESOURCES`/`CAPTURE_PENDING` completes asynchronously), and returns the frozen snapshot. `automotive-operations` then verifies no `ACTIVE` `cart_switch_fences` and persists `checkout_attempt` (`expires_at = clock_timestamp() + INTERVAL '10 minutes'`, `locked_keys`, `checkout_fencing_token`) in PostgreSQL.
  - *Active-Checkout Line Protection (Redis + PG Fallback)*: While `cart:checkout-lock:{customer_id}` is present, `ACT-OPS-017` rejects mutations to `locked_keys` with `409 CART_LINE_LOCKED_BY_ACTIVE_CHECKOUT`. If `cart:checkout-lock:{customer_id}` is **absent** (evicted or expired), `ACT-OPS-017` checks PostgreSQL `checkout_attempt` (`idx_uk_active_checkout_customer`) and `cart_switch_fences` (`uq_active_cart_switch_fence`): if an active attempt or switch fence exists, it rehydrates the Redis lock and rejects (`409`); unrelated keys remain mutable when only checkout is active.
- **Safe Post-Checkout Snapshot Cleanup & Recovery (`P4-DEC-09`)**:
  - *Completion Marker*: `cart:checkout-done:{checkout_attempt_id}` (TTL `86,400`s / 24h) + PostgreSQL `checkout_attempt.cart_cleaned_at`.
  - *On `CONFIRMING_RESOURCES` / `CAPTURE_PENDING` & Completion*: Transitioning to `CONFIRMING_RESOURCES`/`CAPTURE_PENDING` refreshes `cart:checkout-lock:{customer_id}` TTL so asynchronous completion callbacks retain protection. `CHECKOUT_COMPLETE_CLEANUP` reads `locked_keys` and `checkout_fencing_token` from **PostgreSQL `checkout_attempt`** (surviving Redis lock loss or pod restarts), checks `cart:checkout-done:{checkout_attempt_id}` / `cart_cleaned_at` (no-op on duplicate callbacks), runs token-fenced Lua to remove **only** `locked_keys` from `cart:account:{customer_id}` (preserving later unrelated edits), increments `version`, deletes `cart:checkout-lock:{customer_id}` if `fencing_token` matches, sets `cart:checkout-done:{checkout_attempt_id}`, and marks `checkout_attempt` `COMPLETED` (`cart_cleaned_at = clock_timestamp()`).
  - *On `FAILED` / `CANCELLED` / `EXPIRED_UNAUTHORIZED`*: Once PostgreSQL `checkout_attempt` reaches a failed/cancelled/genuinely expired terminal state (and `stock_reservation_group` is released/expired), token-fenced Lua unlock (`if lock.fencing_token == :token then DEL cart:checkout-lock:{customer_id}`) releases `locked_keys` **without deleting or altering any cart contents**. Stale callbacks with mismatched `fencing_token` are ignored as no-ops.

---

## 4. Local ACID Transaction Boundaries

1. **Single-Store Unified Checkout Initiation (`ACT-OPS-002`, `P5-DEC-02`, `P5-DEC-03`, `P5-DEC-08`)**:
   `BEGIN` → Insert `checkout_attempt` (`store_id`, `selected_vehicle_snapshot`, `expires_at = clock_timestamp() + INTERVAL '10 minutes'`, `locked_keys`, `checkout_fencing_token`) → Insert `orders` (`store_id`, `PENDING_PAYMENT`) → Insert `order_items` (`store_id`) → Insert `checkout_saga_instance` → `COMMIT`. Authoritative price/material/fitment validation (`automotive-product`), single-store stock hold (`POST /inventory/reservations`), and atomic bay+appointment hold (`store-management` `POST /bays/reservations` passing the same `expires_at`) occur over HTTP **outside** this SQL transaction; any failure compensates acquired holds and transitions `checkout_attempt` to `FAILED`.
2. **Atomic Work-Order Service Completion, Entitlement Redemption & Parent Status Derivation (`P8-DEC-04`, `P8-DEC-08`)**:
   - **Mandatory Parent-First Lock Order**: Every parent-status-changing transaction (`ACT-OPS-012` start, `ACT-OPS-014` complete, pre-work cancel) **must** acquire locks in the exact order: **`work_orders` (`FOR UPDATE`) $\to$ `work_order_services` (`FOR UPDATE`) $\to$ `service_entitlements` (`FOR UPDATE`)**. This serializes concurrent service transitions on the same visit, prevents deadlocks, and ensures parent status derivation under `READ COMMITTED` always sees all prior committed child states.
   ```sql
   BEGIN;
   -- 1. Lock parent work_orders FIRST to serialize concurrent child transitions on the same visit
   SELECT id, status, version
   FROM automotive_operations.work_orders
   WHERE id = :work_order_id
   FOR UPDATE;

   -- 2. Lock target work_order_services row SECOND (replay if completion_operation_id already committed)
   SELECT wos.id, wos.work_order_id, wos.entitlement_id, wos.employee_id, wos.status, wos.version, wos.completion_operation_id
   FROM automotive_operations.work_order_services wos
   WHERE wos.id = :work_order_service_id
     AND wos.work_order_id = :work_order_id
   FOR UPDATE;
   -- If completion_operation_id = :operation_id -> COMMIT/return stored 200 OK (duplicate retry; no second redemption).
   -- Else verify assigned employee_id == :caller_employee_id, store scope, status = 'IN_PROGRESS',
   -- version = :expected_version, and prerequisite physical fulfillment ack if installation-bound.

   -- 3. Lock associated service_entitlements row THIRD
   SELECT id, status, redeemed_at
   FROM automotive_operations.service_entitlements
   WHERE id = :entitlement_id
   FOR UPDATE;

   -- 4. Transition child service & redeem entitlement atomically
   UPDATE automotive_operations.work_order_services
   SET status = 'COMPLETED',
       completed_at = clock_timestamp(),
       completion_operation_id = :operation_id,
       version = version + 1,
       updated_at = clock_timestamp()
   WHERE id = :work_order_service_id
     AND employee_id = :caller_employee_id
     AND status = 'IN_PROGRESS'
     AND version = :expected_version;

   UPDATE automotive_operations.service_entitlements
   SET status = 'REDEEMED',
       work_order_service_id = :work_order_service_id,
       redeemed_at = clock_timestamp(),
       version = version + 1,
       updated_at = clock_timestamp()
   WHERE id = :entitlement_id
     AND status IN ('SCHEDULED', 'IN_PROGRESS')
     AND redeemed_at IS NULL; -- affected_rows = 1; duplicate requests cannot redeem twice

   -- 5. Recompute parent work_orders.status AFTER child update while holding work_orders FOR UPDATE
   UPDATE automotive_operations.work_orders wo
   SET status = CASE
           WHEN counts.total = counts.completed THEN 'COMPLETED'
           WHEN counts.completed > 0 THEN 'PARTIALLY_COMPLETED'
           WHEN counts.in_progress > 0 THEN 'IN_PROGRESS'
           ELSE 'PENDING'
       END,
       completed_at = CASE WHEN counts.total = counts.completed THEN clock_timestamp() ELSE NULL END,
       version = version + 1,
       updated_at = clock_timestamp()
   FROM (
       SELECT work_order_id,
              COUNT(*) AS total,
              COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed,
              COUNT(*) FILTER (WHERE status = 'IN_PROGRESS') AS in_progress
       FROM automotive_operations.work_order_services
       WHERE work_order_id = :work_order_id
       GROUP BY work_order_id
   ) counts
   WHERE wo.id = counts.work_order_id;

   -- 6. Emit WorkOrderServiceCompletedEvent (and WorkOrderCompletedEvent when derived status = 'COMPLETED')
   INSERT INTO automotive_operations.outbox_event (...) VALUES (...);
   COMMIT;
   ```
   - **Two-Employee Concurrent Completion Example**: Work order `WO-1` has two `IN_PROGRESS` services (`S1` assigned to `E1`, `S2` assigned to `E2`). `E1` and `E2` call `complete` simultaneously. Both execute `SELECT ... FROM work_orders WHERE id = 'WO-1' FOR UPDATE`. `E1` acquires the `WO-1` lock first (`E2` blocks on `WO-1`), transitions `S1 -> COMPLETED` + `E1_entitlement -> REDEEMED`, recomputes `counts = (total=2, completed=1, in_progress=1)` $\to$ `WO-1.status = 'PARTIALLY_COMPLETED'`, and commits. `E2` now acquires the `WO-1` lock, transitions `S2 -> COMPLETED` + `E2_entitlement -> REDEEMED`, recomputes `counts = (total=2, completed=2, in_progress=0)` seeing `E1`'s committed `S1 = COMPLETED`, sets `WO-1.status = 'COMPLETED'`, emits `WorkOrderCompletedEvent`, and commits.
3. **Serialized Purchased-Product Allocation Association (`P8-DEC-03`)**:
   ```sql
   BEGIN;
   -- Lock affected product order_items in deterministic ascending UUID order to serialize concurrent claims
   SELECT id, quantity, item_type FROM automotive_operations.order_items
   WHERE order_id = :order_id AND id = ANY(:product_order_item_ids)
   ORDER BY id ASC FOR UPDATE;
   -- Verify item_type = 'PHYSICAL_PRODUCT', service_order_item.item_type = 'SERVICE', and for each product line:
   -- SELECT COALESCE(SUM(allocated_quantity), 0) FROM automotive_operations.order_service_product_allocations
   -- WHERE product_order_item_id = :product_order_item_id;
   -- Require existing_allocated + :new_alloc_qty <= product_order_item.quantity (else ROLLBACK -> 409 PRODUCT_ALLOCATION_EXCEEDS_PURCHASED_QTY)
   INSERT INTO automotive_operations.order_service_product_allocations (...) VALUES (...);
   COMMIT;
   ```
4. **Crash-Recoverable One-Time Pickup Handover (`CHK-21`, `CHK-22`, `P8-DEC-06`)**:
   - **TX1 (Durable Fulfillment Intent)**: Lock `order_pickup_handovers WHERE id = :id FOR UPDATE`, enforce `status = 'ACTIVE' AND expires_at > clock_timestamp() AND attempt_count < 5`, verify keyed `pin_hmac`, set `status = 'FULFILLMENT_PENDING'`, `used_at = clock_timestamp()`, and `COMMIT` (PIN cannot be reused).
   - **Remote Call (Outside TX1)**: Call `automotive-product` `ACT-PRD-031` with the stored `handover_operation_id`.
   - **TX2 / Crash Recovery**: On `200 OK` (or idempotent replay), set `status = 'FULFILLED'`, `fulfilled_at = clock_timestamp()`. On crash/timeout, leave `FULFILLMENT_PENDING` or set `FULFILLMENT_UNCERTAIN`; `CheckoutSagaRecoveryJob` / `PickupHandoverReconciliationWorker` retries `ACT-PRD-031` with the **same `handover_operation_id`** (`inventory_operation_batch.operation_id UNIQUE` prevents double stock deduction).
3. **Serialized Concurrent Refund Claim & Reconciliation (`ACT-OPS-007`)**:
   - **TX1 (Claim & Reserve Refundable Balance)**:
     ```sql
     BEGIN;
     -- 1. Serialize competing refund requests for the same payment
     SELECT id, order_id, checkout_attempt_id, captured_amount_cents, pending_refund_cents, refunded_amount_cents
     FROM automotive_operations.payment_records
     WHERE order_id = :order_id
     FOR UPDATE;

     -- 2. Idempotent claim check on idempotency_key; if absent, verify:
     --    requested_amount_cents <= captured_amount_cents - refunded_amount_cents - pending_refund_cents
     UPDATE automotive_operations.payment_records
     SET pending_refund_cents = pending_refund_cents + :approved_amount_cents,
         version = version + 1,
         updated_at = clock_timestamp()
     WHERE id = :payment_record_id
       AND (refunded_amount_cents + pending_refund_cents + :approved_amount_cents) <= captured_amount_cents;
     -- affected_rows = 1 (else ROLLBACK and return 409 REFUND_EXCEEDS_CAPTURED_BALANCE)

     INSERT INTO automotive_operations.payment_refunds (
         order_id, checkout_attempt_id, payment_record_id, invoice_id,
         refund_scope, saga_step_id, idempotency_key,
         requested_amount_cents, approved_amount_cents,
         stripe_reason, internal_reason_code, audit_notes, status
     ) VALUES (..., :invoice_id_or_null, :refund_scope, :saga_step_id_or_null, ..., 'PENDING');
     COMMIT;
     ```
   - **Stripe Call (Outside TX1)**: Call `POST /v1/refunds` with `Idempotency-Key: :idempotency_key`.
   - **TX2 (Finalize or Hold Uncertain)**: On Stripe success, lock `payment_records FOR UPDATE`, decrement `pending_refund_cents`, increment `refunded_amount_cents`, mark `payment_refunds = 'SUCCEEDED'` (`reconciled_at = clock_timestamp()`), and emit `RefundProcessedEvent` via `outbox_event`. For `PRE_INVOICE_COMPENSATION` refunds (`invoice_id IS NULL`), `order_invoices` remains unissued while `payment_refunds` (`saga_step_id`, `internal_reason_code`, `audit_notes`, `stripe_refund_id`) + `outbox_event` provide the complete audit and reconciliation trail. On definitive Stripe rejection, decrement `pending_refund_cents` and mark `FAILED`. On timeout/5xx, keep `pending_refund_cents` reserved and mark `REFUND_UNCERTAIN` for `PaymentReconciliationWorker` (preventing concurrent requests from double-spending the uncertain balance).
4. **Cross-Order Mismatch Rejection Example**:
   - Attempting `INSERT INTO automotive_operations.payment_refunds (order_id, checkout_attempt_id, payment_record_id, invoice_id, ...)` pairing `order_id = ord-A` with `payment_record_id = pay-B` (from `ord-B`) is rejected atomically by PostgreSQL with `SQLSTATE 23503 (foreign_key_violation)` on `fk_refund_payment_purchase` and `fk_refund_invoice_order`.
5. **Two-Stage Crash-Safe Stripe Webhook Pipeline (`ACT-OPS-008`)**:
   - **Pre-TX**: Verify raw-body `Stripe-Signature` HMAC (`400`/`401` on failure).
   - **TX1 (Durable Receipt)**: `INSERT INTO automotive_operations.payment_webhook_events (...) VALUES (..., 'RECEIVED') ON CONFLICT (stripe_event_id) DO NOTHING`. If TX1 fails, return `500` so Stripe retries.
   - **TX2 (Fenced Claim & Business Transition)**:
     ```sql
     BEGIN;
     UPDATE automotive_operations.payment_webhook_events
     SET processing_status = 'PROCESSING',
         lease_owner = :worker_id,
         lease_expires_at = clock_timestamp() + INTERVAL '60 seconds',
         attempt_count = attempt_count + 1
     WHERE stripe_event_id = :stripe_event_id
       AND (processing_status IN ('RECEIVED', 'FAILED')
            OR (processing_status = 'PROCESSING' AND lease_expires_at < clock_timestamp()))
     RETURNING *;
     -- Lock checkout_attempt -> orders -> payment_records FOR UPDATE, apply monotonic transition
     -- (out-of-order stale events become IGNORED_DUPLICATE), then mark PROCESSED:
     UPDATE automotive_operations.payment_webhook_events
     SET processing_status = 'PROCESSED', processed_at = clock_timestamp(),
         lease_owner = NULL, lease_expires_at = NULL
     WHERE stripe_event_id = :stripe_event_id AND lease_owner = :worker_id;
     COMMIT;
     ```
   - **Ack & Crash Recovery**: Return `200 OK` only after TX1/TX2 commits. Crashes after TX1 or mid-TX2 leave the event `RECEIVED` or expired `PROCESSING` for `PaymentReconciliationWorker`.
6. **Paid-Service Entitlement Issuance, Fenced Claiming, Reconciliation & At-Most-Once Redemption (`P7-DEC-01`, `P7-DEC-02`, `P7-DEC-07`)**:
   - **Issuing 1 Row Per Purchased Unit (ONLY After Confirmed Payment Capture — `P6-DEC-01`, `P7-DEC-01`)**:
     - Failed payment capture **never** creates a usable `AVAILABLE` or `SCHEDULED` entitlement (any pre-capture `PENDING_PAYMENT` placeholder transitions to `CANCELLED`). When `payment_records.status` transitions to `CAPTURED`, `automotive-operations` inserts 1 row per unit (`1..quantity`): for checkout-booked services (`SCHEDULE_NOW`), it **explicitly sets `status = 'SCHEDULED'`, `current_appointment_id = :confirmed_appointment_id`, `scheduled_operation_id = :checkout_attempt_id`** and emits `CheckoutEntitlementsLinkedEvent` (`appointment_id`, `order_item_id`, `entitlement_ids[]`) so `store-management` idempotently binds `appointment_services.entitlement_id` (`WHERE entitlement_id IS NULL`) even if an initial synchronous ack is lost.
     ```sql
     INSERT INTO automotive_operations.service_entitlements (
         order_id, order_item_id, unit_sequence, customer_id, store_id,
         service_id, service_code, selected_vehicle_snapshot,
         status, current_appointment_id, scheduled_operation_id, issued_at, expires_at
     )
     SELECT :order_id, :order_item_id, gs.seq, :customer_id, :store_id,
            :service_id, :service_code, :vehicle_snapshot,
            CASE WHEN :is_scheduled_at_checkout THEN 'SCHEDULED' ELSE 'AVAILABLE' END,
            CASE WHEN :is_scheduled_at_checkout THEN :confirmed_appointment_id ELSE NULL END,
            CASE WHEN :is_scheduled_at_checkout THEN :checkout_attempt_id ELSE NULL END,
            clock_timestamp(), NULL -- No automatic expiry in V1
     FROM generate_series(1, :quantity) AS gs(seq)
     ON CONFLICT (order_item_id, unit_sequence) DO NOTHING;
     ```
   - **Claiming an Entitlement for Schedule Later (`SCHEDULING` + Monotonic `fencing_generation`)**:
     ```sql
     UPDATE automotive_operations.service_entitlements
     SET status = 'SCHEDULING',
         active_attempt_id = :attempt_id,
         fencing_generation = fencing_generation + 1,
         lease_expires_at = clock_timestamp() + INTERVAL '5 minutes',
         version = version + 1,
         updated_at = clock_timestamp()
     WHERE id = :entitlement_id
       AND customer_id = :customer_id
       AND store_id = :store_id
       AND (status = 'AVAILABLE' OR (status = 'SCHEDULING' AND lease_expires_at < clock_timestamp()))
     RETURNING fencing_generation;
     ```
   - **Reconciling Uncertain Scheduling & Expired Leases**: If the call to `store-management` times out or lease expires, `EntitlementSchedulingReconciliationJob` **first queries `store-management` by `operation_id`** (`GET /api/v1/appointments/by-operation/{operationId}`): if `BOOKED`, transitions `service_entitlements` to `SCHEDULED`; if definitely not created, releases `SCHEDULING -> AVAILABLE` (never blindingly unlocking an already-booked appointment).
   - **At-Most-Once Terminal Redemption (After Part 8 Service Completion)**:
     ```sql
     UPDATE automotive_operations.service_entitlements
     SET status = 'REDEEMED',
         work_order_service_id = :work_order_service_id,
         redeemed_at = clock_timestamp(),
         version = version + 1,
         updated_at = clock_timestamp()
     WHERE id = :entitlement_id
       AND status IN ('SCHEDULED', 'IN_PROGRESS')
       AND redeemed_at IS NULL; -- affected_rows = 1; duplicate completion events update 0 rows
     ```

---

## Local Outbox & Consumer Inbox Tables (`automotive_operations`)

- **Messaging Role**: **Producer & Consumer**
- **Service-Owned Flyway Instantiation**: Instantiates both `automotive_operations.outbox_event` (produces `OrderConfirmedEvent`, `OrderCancelledEvent`, `QuoteApprovedEvent`, `WorkOrderCompletedEvent`) and `automotive_operations.consumer_inbox` (consumes `ProductPriceChangedEvent`, `StockAllocationConfirmedEvent`) via `backend/services/automotive-operations/src/main/resources/db/migration/V*.sql`.
- **Canonical Schema Reference**: Follow the exact `outbox_event` / `consumer_inbox` DDL, T1/T2/T3 boundaries, and retry rules in [`../events-and-projections.md`](../events-and-projections.md) (no shared cross-service tables; DDL is instantiated in `automotive_operations` within `automotive_operations_db`).
