# Comprehensive Cross-Service Business Workflows & Distributed Sagas

> **Status**: AUTHORITATIVE DISTRIBUTED WORKFLOW SPECIFICATION (Phase 2F-B-R2)
> **Scope**: 12 Master Business Workflows covering 70 Granular Operational Scenarios

---

## 1. Master Workflow Catalog Overview

The platform coordinates distributed business capabilities across 7 target independently deployed Spring Boot microservices (`appointment` merged into `store-management` per `P5-DEC-01`). This document defines the end-to-end sequences, local ACID boundaries, failure recovery paths, and activity mappings for all major business workflows.

```
Master Business Workflows
  ├── WF-01: Vehicle Fitment Search & Catalog Exploration
  ├── WF-02: Shopping Cart Management & Multi-Tier Revalidation
  ├── WF-03: Multi-Store Cart Detection & Partitioned Authorization
  ├── WF-04: Mixed Tire & Service Installation Checkout Saga
  ├── WF-05: Product-Only In-Store Pickup Checkout
  ├── WF-06: Standalone Service Appointment Booking
  ├── WF-07: Unscheduled Service Entitlement (SCHEDULE_LATER) Redemption
  ├── WF-08: Workshop Execution, Inspection & Supplemental Quote Approval
  ├── WF-09: Physical Inventory Restocking & Guarded Adjustments (Transfers/Quarantine DEFERRED_BY_OWNER_V1)
  ├── WF-10: Used-Vehicle Sales Inquiry, Deposit & Digital Contract Execution
  ├── WF-11: Distributed Saga Failure Recovery & Crash Janitor
  └── WF-12: Transactional Outbox Event Dispatch & Dead-Letter Processing
```

---

## 2. Customer Shopping & Fitment Workflows

### WF-01: Vehicle Fitment Search & Catalog Exploration
- **Trigger**: Customer enters Year/Make/Model/Trim (YMMT) or license plate/VIN on web or mobile.
- **Participating Services**: `automotive-product` (:8092), `identity-access` (:8096).
- **Sequence**:
  1. Client queries `GET /api/v1/automotive/products/fitment/lookup?year=2022&make=Toyota&model=RAV4&trim=XLE`.
  2. `automotive-product` queries `fitment_specification` to return OEM front/rear tire sizes (e.g., `225/65R17 102H`).
  3. If user is authenticated, client invokes `POST /api/v1/identity/garage/vehicles` to save vehicle to garage.
  4. Client queries `GET /api/v1/automotive/products/catalog/tires?size=225/65R17` with optional store filter.
  5. Search engine returns matching tires with MSRP and real-time branch availability.
- **Activities Involved**: `ACT-PRD-003`, `ACT-PRD-004`, `ACT-PRD-001`, `ACT-IDN-005`.

### WF-02: Mandatory Preferred Store, Authenticated Single-Store Cart, Targeted SSE & Store-Switch Reset (`P4-DEC-01`, `P4-DEC-06`, `P5-DEC-02`, `P5-DEC-09`, `P11-DEC-03`, `P11-DEC-04`, `P11-DEC-05`)
- **Trigger**: Authenticated customer (OIDC `(iss, sub)` resolved to application `customer_id`) completes preferred-store onboarding (`PUT /api/v1/identity/customers/me/preferred-store`), adds/updates items in `cart:account:{customer_id}`, switches preferred stores, or opens the cart/slot view across Web/Android/iOS.
- **Participating Services**: `identity-access` (:8096), `automotive-operations` (:8091), `automotive-product` (:8092), `store-management` (:8098).
- **Sequence**:
  1. Customer authenticates and retrieves `GET /api/v1/identity/customers/me` (`ACT-IDN-009`). If `preferred_store_id IS NULL` (`ONBOARDING_INCOMPLETE`) or `INACTIVE`, `customer-web` (dedicated onboarding layout) and `customer-mobile` (dedicated route group outside `(tabs)`) require mandatory store selection via `ACT-STR-001`/`002` and `ACT-IDN-010` before entering the normal application (`P11-DEC-19`); backend `ACT-IDN-004` rejects non-allowlisted business endpoints (`409`).
  2. Client calls `POST /api/v1/automotive/operations/cart/items` with `expected_generation`, `expected_version`, `mutation_id`, `store_id` (validated against `preferred_store_id`), `(item_type, item_id)`, and `selected_vehicle` (required on first `SERVICE` line; single vehicle per cart per `P5-DEC-03`).
  3. Switching preferred stores with a populated cart requires explicit confirmation and executes `ACT-IDN-010` $\to$ `store-management` active check (`ACT-STR-002`) $\to$ `POST /api/v1/automotive/operations/cart/switch-store` (serialized via `ao-cart-coord:{customer_id}` + `cart_coordination_state` + `cart_switch_fences` `CART_RESET_APPLIED` + `cart_generation` fencing) $\to$ optimistic versioned update of `customers.preferred_store_id` $\to$ token-fenced `DELETE /cart/switch-lock` (`P11-DEC-20`, `P11-DEC-21`).
  4. Active authenticated SSE connections (`GET /events/stream`) receive `CART_UPDATED`, `INVENTORY_AVAILABILITY_CHANGED`, `PHYSICAL_PRODUCT_PRICE_CHANGED`, `STORE_SERVICE_PRICE_CHANGED`, and `SERVICE_SLOT_AVAILABILITY_CHANGED` (scoped by `(store_id, date_window, duration)`).
  5. On reconnect, page focus, or `POST /cart/validate`, client fetches authoritative Redis cart, `automotive-product` batch prices/balances, and `store-management` advisory slots.
- **Activities Involved**: `ACT-IDN-009`, `ACT-IDN-010`, `ACT-OPS-017`, `ACT-OPS-019`, `ACT-PRD-006`, `ACT-PRD-023`, `ACT-APT-001`.

### WF-03: Single-Store Unified Checkout & Separate Internal Fulfillment (`P5-DEC-02`, `P5-DEC-04` — Supersedes Multi-Store Checkout)
- **Trigger**: Authenticated customer selects Proceed to Checkout for their single-store cart (physical-only, service-only, or mixed).
- **Participating Services**: `automotive-operations` (:8091), `automotive-product` (:8092), `store-management` (:8098).
- **Sequence**:
  1. Client calls `POST /api/v1/automotive/operations/checkout/sessions` with `cart_id`, `cart_version`, `store_id`, `approved_total_cents`, and `requested_slot` (required when any service has `requires_store_materials = TRUE`).
  2. `automotive-operations` freezes the cart snapshot, validates single-store, single-vehicle, store service offerings, material fitment, and authoritative USD prices (`POST /catalog/prices:batch`).
  3. `automotive-operations` creates **one** `checkout_attempt` (`expires_at = T0 + 10m`) and **one** single-store `orders` record, then reserves physical stock (including required store-supplied materials) in `automotive-product` and bay+appointment in merged `store-management` (:8098) using the **same** 10-minute `expires_at`.
  4. One customer payment covers the entire order; physical delivery and service work execution proceed as separate internal workflows.
- **Activities Involved**: `ACT-OPS-002`, `ACT-PRD-008`, `ACT-PRD-023`, `ACT-STR-007`.

---

## 3. Distributed Checkout Sagas

### WF-04: Mixed Tire & Service Installation Checkout Saga (`P5-DEC-01`, `P5-DEC-08`)
- **Trigger**: Customer enters checkout for 4 tires + installation appointment at Store #101.
- **Saga Orchestrator**: `automotive-operations` (:8091).
- **Participants**: `automotive-product` (:8092), `store-management` (:8098, *includes Appointment Management*), `notification` (:8095), Stripe.

```mermaid
sequenceDiagram
    autonumber
    actor Customer
    participant Ops as automotive-operations (:8091)
    participant Prod as automotive-product (:8092)
    participant Store as store-management (:8098)
    participant Stripe as Stripe API
    participant Notif as notification (:8095)

    Customer->>Ops: POST /checkout/sessions (Store #101, Vehicle, Slot)
    Note over Ops: 1. Persist checkout_attempt (expires_at = T0+10m)<br/>1 Single-Store Order + Saga State
    Ops->>Prod: POST /inventory/reservations (Store #101 physical + service materials, expires_at)
    Prod-->>Ops: 201 Created (ReservationGroup #G101, expires_at = T0+10m)
    Note over Ops: Hold Bay + Appointment Atomically in Merged Store-Management
    Ops->>Store: POST /bays/reservations (Store #101, Slot, Vehicle, Services, expires_at)
    Store-->>Ops: 201 Created (BayHold #B101 + Appt #A101 HELD, expires_at = T0+10m)
    Note over Ops: Customer initiates payment (ACT-OPS-003, capture_method=manual)
    Ops->>Stripe: Create/Confirm PaymentIntent (capture_method=manual, Idempotency-Key)
    Stripe-->>Ops: requires_capture (Authorized)
    par Confirm Holds Before 10m Deadline (P6-DEC-01, P6-DEC-04)
        Ops->>Prod: POST /reservations/G101/confirm (operation_id)
        Prod-->>Ops: 200 OK (Stock Allocated)
    and Confirm Bay & Appointment Locally
        Ops->>Store: POST /bays/reservations/B101/confirm (operation_id)
        Store-->>Ops: 200 OK (Bay + Appointment CONFIRMED)
    end
    Ops->>Stripe: POST /v1/payment_intents/{id}/capture (Idempotency-Key)
    Stripe-->>Ops: 200 OK (succeeded / Captured)
    Note over Ops: Issue immutable order_invoices, Order -> PAID<br/>Fenced Cart Cleanup + Outbox Event (OrderConfirmedEvent)
    Ops-->>Customer: 200 OK / 202 Accepted + SSE (Order + Appointment Confirmed)
    Ops-)Notif: Publish Event: OrderConfirmedEvent
```

#### Failure Compensations in WF-04 (`P6-DEC-02`, `P6-DEC-04`):
- **Case A: Inventory Hold Fails**: Checkout entry immediately returns `409 INSUFFICIENT_STOCK` with per-line diagnostics; no downstream holds or payment attempted.
- **Case B: Bay Hold Fails**: Saga compensates `DELETE /reservations/G101` on `automotive-product`, unlocks Redis cart, and sets `checkout_attempt = FAILED` (`failure_code = BAY_SLOT_UNAVAILABLE`).
- **Case C: Payment Authorization Declined**: Saga sets `payment_records = AUTHORIZATION_DECLINED`, releases bay (`DELETE /bays/reservations/B101`) and stock (`DELETE /reservations/G101`), preserves cart, and sets `checkout_attempt = FAILED` (`failure_code = PAYMENT_DECLINED`).
- **Case D: Timeout / Crash During Confirm or Capture**: `CheckoutSagaRecoveryJob` / `PaymentReconciliationWorker` reconciles `UNKNOWN` / `CAPTURE_UNCERTAIN` steps using original `operation_id` and `stripe_idempotency_key` before compensating or completing forward. If capture fails after stock+bay confirm, Saga compensates committed allocations/bookings.

---

## 4. Appointment & Workshop Operations

### WF-07: Unscheduled Service Entitlement (SCHEDULE_LATER) Scheduling *(Part 7 — `P7-DEC-01`, `P7-DEC-02`, `P7-DEC-07`)*
- **Trigger**: Customer purchased a **material-free** service (`requires_store_materials = FALSE`) online with `SCHEDULE_LATER` (`service_entitlements.status = 'AVAILABLE'`, no V1 auto-expiry) and is now booking an appointment. *(Parts-dependent services must be scheduled at checkout per `P5-DEC-07`.)*
- **Participating Services**: `automotive-operations` (:8091, *Entitlement Owner*), `store-management` (:8098, *Appointment Management + Bay Scheduling*), `notification` (:8095).
- **Coordination Protocol**:
  1. Customer submits `POST /api/v1/appointments/entitlements/schedule` with `entitlement_ids`, `store_id`, and `requested_slot` (no `bay_id`).
  2. `automotive-operations` persists `entitlement_scheduling_attempts` (`CLAIMED`, `operation_id`, `canonical_request_hash`) and atomically claims `service_entitlements` (`AVAILABLE -> SCHEDULING`, operations-allocated monotonic `fencing_generation`, 5m lease).
  3. `store-management` atomically creates `service_appointments` (`BOOKED`), `appointment_services` (`uq_active_appt_entitlement`), and `bay_schedule_entries` (`CONFIRMED`) by `operation_id`.
  4. `automotive-operations` transitions `service_entitlements` to `SCHEDULED` (`REDEEMED` occurs **only** after Part 8 task completion). On timeout, `EntitlementSchedulingReconciliationJob` queries `store-management` by `operation_id` before releasing any claim.
- **Activities Involved**: `ACT-APT-010`, `ACT-STR-007`, `ACT-STR-008`, `ACT-OPS-004`, `ACT-NOT-003`.

### WF-08: Simplified Workshop Execution & Local Entitlement Redemption (`P8-DEC-01`–`P8-DEC-08`)
- **Trigger**: Vehicle arrives at shop; staff checks in appointment (`BOOKED -> CHECKED_IN`) and opens `work_orders` + `work_order_services` (`work_order_tasks` retired; `ACT-OPS-021`/`022` supplemental quotes `DEFERRED_BY_OWNER_V1`).
- **Participating Services**: `store-management` (:8098), `automotive-operations` (:8091), `automotive-product` (:8092), `notification` (:8095).
- **Sequence**:
  1. Staff checks in vehicle (`store-management`); `automotive-operations` creates 1 `work_orders` (`UNIQUE (appointment_id)`) and 1 `work_order_services` (`PENDING`) per purchased service unit (`UNIQUE (entitlement_id)`).
  2. Store manager assigns one `employee_id` per `work_order_services` row (`ACT-OPS-011`).
  3. Assigned employee starts service (`PENDING -> IN_PROGRESS`, `ACT-OPS-012`); parent `work_orders.status` derives `IN_PROGRESS`.
  4. For installation-bound physical products (`order_service_product_allocations`), physical fulfillment is acknowledged once via `ACT-PRD-031` (no duplicate deduction, no damaged-part/quarantine workflow per `P8-DEC-05`).
  5. Assigned employee completes service (`ACT-OPS-014`): in **one local `automotive-operations` TX**, `work_order_services` $\to$ `COMPLETED`, `service_entitlements` $\to$ `REDEEMED`, and parent `work_orders.status` recomputes (`PARTIALLY_COMPLETED` or `COMPLETED`).
  6. When `work_orders.status = 'COMPLETED'`, `WorkOrderCompletedEvent` triggers `store-management` to transition `service_appointments` (`IN_SERVICE -> COMPLETED`) idempotently.
- **Activities Involved**: `ACT-APT-007`, `ACT-OPS-010`, `ACT-OPS-011`, `ACT-OPS-012`, `ACT-OPS-014`, `ACT-PRD-031`, `ACT-NOT-003`.

---

## 5. Used-Vehicle Sales Journey

### WF-10: Used-Vehicle Sales Inquiry, Deposit & Digital Contract Execution
- **Trigger**: Customer places $500 refundable deposit on a 2021 Ford F-150 (VIN: 1FTFW1E8...).
- **Participating Services**: `vehicle-sales` (:8093), `vehicle-product` (:8094), `notification` (:8095), Stripe.
- **Sequence**:
  1. Customer clicks "Place Holding Deposit" on vehicle details page.
  2. `vehicle-sales` calls `POST /api/v1/vehicles/inventory/{vin}/hold` on `vehicle-product`.
  3. `vehicle-product` executes conditional update setting vehicle status to `DEPOSIT_HOLD` for 72 hours.
  4. Customer completes $500 deposit via Stripe.
  5. `vehicle-sales` logs Deal record; assigns dealership sales representative.
  6. Sales rep finalizes terms; triggers `POST /deals/{id}/contracts` to generate digital purchase agreement.
  7. Customer signs contract via DocuSign/embedded signing integration.
  8. Full payment cleared (financing / wire transfer).
  9. Dealership handover completed; `vehicle-sales` calls `POST /vehicles/inventory/{vin}/sold`.
  10. Vehicle status permanently marked `SOLD` (terminal state).
- **Activities Involved**: `ACT-SAL-002`, `ACT-SAL-003`, `ACT-SAL-005`, `ACT-SAL-007`, `ACT-VEH-002`.

---

## 6. Background Reliability & Recovery Workflows

### WF-11: Distributed Saga Failure Recovery & Crash Janitor
- **Trigger**: Scheduled background worker runs every 60 seconds across microservices.
- **Participating Services**: `automotive-operations` (:8091), `automotive-product` (:8092), `store-management` (:8098).
- **Sequence**:
  1. `ReservationJanitorJob` in `automotive-product` queries `stock_reservation` where `status = 'HELD'` and `expires_at < NOW()`.
  2. For each expired hold, it atomically releases stock (`quantity_reserved = quantity_reserved - N`) and marks reservation `EXPIRED`.
  3. `BayReservationJanitorJob` in `store-management` performs identical cleanup for unconfirmed bay holds.
  4. `CheckoutSagaRecoveryJob` in `automotive-operations` queries `checkout_saga_instance` where `status = 'IN_PROGRESS'` and `updated_at < NOW() - 5m`.
  5. Evaluates last recorded step against Stripe/Product/Store APIs; resumes forward completion or issues compensating rollbacks.
- **Activities Involved**: `ACT-PRD-019`, `ACT-STR-010`, `ACT-OPS-006`.
