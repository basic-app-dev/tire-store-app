# Microservice Architecture Specification: `automotive-operations`

> **Service Identity**: `automotive-operations` (Port 8091)
> **Status**: AUTHORITATIVE IMPLEMENTATION SPECIFICATION (Phase 2F-B-R2)
> **Primary Authority**: Shopping Carts, Checkout Saga Orchestration, Commercial Orders, Customer Payments, In-Store Pickup Verification, Work Orders & Supplemental Quotes
> **Storage**: PostgreSQL (orders, checkout sagas, work orders, outbox) + Redis (active shopping carts)
> **Consolidated Modules**: 3 Substantive Modules
> **Total Activities Owned**: 22 Activities (`ACT-OPS-001` through `ACT-OPS-022`)
> **Total Unique HTTP Endpoints**: 20 Endpoints (18 customer/staff/internal HTTP routes + 2 background daemon operations)

---

## 1. Domain Boundary & Module Architecture

`automotive-operations` is the central financial and workshop execution orchestrator for the platform. It owns the customer cart lifecycle, drives distributed checkout sagas across downstream microservices, manages commercial order fulfillment, and tracks physical shop execution via multi-task work orders and supplemental repair quotes.

```
automotive-operations (Port 8091)
├── cart/         # MODULE 1: Cart & Checkout Module (7 activities: ACT-OPS-002, 003, 005, 006, 017, 018, 019)
├── order/        # MODULE 2: Order & Commercial Fulfillment Module (8 activities: ACT-OPS-001, 004, 007, 008, 009, 015, 016, 020)
└── workshop/     # MODULE 3: Work Order & Workshop Execution Module (7 activities: ACT-OPS-010, 011, 012, 013, 014, 021, 022)
```

---

## 2. Business Entities & State Machine Transitions

### 2.1 Core Entities Owned (`P4-DEC-01`–`P4-DEC-09`, `P5-DEC-02`–`P5-DEC-08`)

1. `cart` (Redis String JSON at `cart:account:{customer_id}`): `cart_id`, `customer_id` (application-owned UUID resolved from verified OIDC `(iss, sub)` per `P11-DEC-05`), `store_id` (mandatory single store per `P5-DEC-02`), `selected_vehicle` (required when >=1 `SERVICE` line present per `P5-DEC-03`), `version`, `updated_at`, `items[]` keyed by `(item_type, item_id)` (`7-day` TTL; no guest carts in V1).
2. `order_record` (PostgreSQL `orders`): `id`, `order_number`, `customer_id`, `store_id`, `cart_id`, `cart_version`, `selected_vehicle_snapshot`, `status`, `subtotal_cents`, `tax_cents`, `total_amount_cents`, `currency` (`USD`), `created_at` (one single-store commercial order; physical vs service fulfillment separate internally per `P5-DEC-04`).
3. `order_line_item` (PostgreSQL `order_items`): `id`, `order_id`, `store_id`, `item_type` (`PHYSICAL_PRODUCT` | `SERVICE`), `physical_product_id` (nullable XOR), `service_id` (nullable XOR), `sku_code`, `description`, `quantity`, `fulfilled_quantity`, `shipped_quantity`, `delivered_quantity`, `cancelled_quantity`, `unit_price_cents`, `booking_status` (`PARTIALLY_FULFILLED` never triggered solely by `SCHEDULE_LATER`).
4. `checkout_attempt` (PostgreSQL): `id`, `cart_id`, `cart_version`, `customer_id`, `store_id`, `selected_vehicle_snapshot`, `idempotency_key`, `canonical_request_hash`, `immutable_checkout_snapshot`, `checkout_fencing_token`, `locked_keys` (`JSONB`), `reservation_group_id`, `bay_reservation_id`, `payment_intent_id`, `status` (`INITIATED`, `HOLDING_RESOURCES`, `RESOURCES_HELD`, `PAYMENT_PENDING`, `CONFIRMING_RESOURCES`, `CAPTURE_PENDING`, `COMPLETED`, `FAILED`, `CANCELLED`, `EXPIRED_UNAUTHORIZED`, `RECOVERY_REQUIRED`), `failure_code`, `expires_at` (`+10m` shared across stock & bay holds), `cart_cleaned_at`, `created_at`.
   - _One Active Unified Checkout Per Customer (`CHK-04`)_:
     ```sql
     CREATE UNIQUE INDEX idx_uk_active_checkout_customer
     ON automotive_operations.checkout_attempt (customer_id)
     WHERE status IN (
         'INITIATED', 'HOLDING_RESOURCES', 'RESOURCES_HELD',
         'PAYMENT_PENDING', 'CONFIRMING_RESOURCES', 'CAPTURE_PENDING', 'RECOVERY_REQUIRED'
     );
     ```
   - _Payment Provider Mapping_:
     ```sql
     CREATE UNIQUE INDEX idx_uk_payment_intent_active
     ON automotive_operations.checkout_attempt (payment_intent_id)
     WHERE payment_intent_id IS NOT NULL;
     ```
5. `checkout_saga_instance` & `checkout_saga_step` (PostgreSQL): Durable Saga coordinator + per-participant step intents (`operation_id`, `request_hash`, `status`, `attempt_count`, `next_retry_at`, `compensation_status`).
6. `payment_records`, `payment_operations`, `payment_webhook_events`, `order_invoices`, `payment_refunds` (PostgreSQL): Dedicated financial state machine, Stripe operation idempotency log, durable webhook inbox, immutable integer-cent commercial invoices, and guarded refund ledger.
7. `work_order` & `work_order_service` (`work_orders`, `work_order_services` — PostgreSQL, `P8-DEC-01`): Exactly two work-order tables (`work_order_tasks` retired). One `work_orders` row per vehicle visit (`UNIQUE (appointment_id)` / `visit_id`); one `work_order_services` row per purchased service unit (`UNIQUE (entitlement_id)`), with at most one currently assigned `employee_id`.
8. `order_service_product_allocation` & `order_pickup_handover` (PostgreSQL, `P8-DEC-03`, `P8-DEC-06`): Binds purchased physical quantities to required services without double-counting, and secures one-time HMAC-SHA256 pickup handover PINs (`handover_operation_id`).
9. `supplemental_quote` (`DEFERRED_BY_OWNER_V1` in V1 workshop execution per `P8-DEC-01`/`P8-DEC-02`).

### 2.2 Four Separate Authoritative State Machines (`P6-DEC-03`, `P7-DEC-01`)

```text
1. Checkout Attempt / Saga State Machine:
   [INITIATED] --> [HOLDING_RESOURCES] --> [RESOURCES_HELD] --> [PAYMENT_PENDING]
                                                                       |
                                                                       v
   [COMPLETED] <-- [CAPTURE_PENDING] <-- [CONFIRMING_RESOURCES] <------+
        ^                 |                     |
        |                 +--> [RECOVERY_REQUIRED] <---+ (timeouts / uncertain outcomes)
   (async cleanup)  PAYMENT_PENDING / HOLDING_RESOURCES --> [FAILED] | [CANCELLED] | [EXPIRED_UNAUTHORIZED]

2. Payment Record State Machine:
   [NOT_STARTED] --> [AUTHORIZATION_PENDING] --> [REQUIRES_ACTION (3DS)] --> [AUTHORIZED]
                               |                                                  |
                               +--> [AUTHORIZATION_DECLINED]                      v
   [VOIDED] <-- [VOID_PENDING] <---(expired/failed confirm)--- [AUTHORIZED] --> [CAPTURE_PENDING] --> [CAPTURED]
                                                                                       |                  |
                                                                               [CAPTURE_UNCERTAIN]   [PARTIALLY_REFUNDED] / [REFUNDED]
                                                                                       |
                                                                               [MANUAL_RECONCILIATION_REQUIRED]

3. Commercial Order State Machine (distinct from Saga failure codes and fulfillment counters):
   [DRAFT] --> [PENDING_PAYMENT] --> [PAID] --> [PROCESSING] --> [PARTIALLY_FULFILLED] --> [FULFILLED]
                    |                  |
                    +--> [CANCELLED]   +--> [REFUNDED]

4. Order-Line, Entitlement & Work Order State Machines:
   Physical Line: fulfilled_quantity + cancelled_quantity <= quantity; shipped != delivered.
   Service Line:  booking_status IN ('NOT_APPLICABLE', 'ENTITLED_UNSCHEDULED', 'SCHEDULED', 'COMPLETED').
   Entitlement:   [PENDING_PAYMENT] -> [AVAILABLE] <-> [SCHEDULING] -> [SCHEDULED] -> [IN_PROGRESS] -> [REDEEMED]
                    (no V1 expiry; cancel before check-in restores SCHEDULED -> AVAILABLE; commercial cancel -> [CANCELLED]; uncertain -> [RECOVERY_REQUIRED]).
   Work Order Service: [PENDING] -> [IN_PROGRESS] -> [COMPLETED] (employee_id required before IN_PROGRESS; no pause/block/undo in V1).
   Parent Work Order:  Derived strictly from child work_order_services: [PENDING] | [IN_PROGRESS] | [PARTIALLY_COMPLETED] | [COMPLETED] (+ [CANCELLED] if cancelled before work starts).
```

---

## 3. Module Specifications & Business Activities

### 3.1 Module 1: Cart & Checkout Module

#### ACT-OPS-017: Add / Update Item in Authenticated Account Cart (Redis Lua — `P4-DEC-01`, `P4-DEC-02`, `P4-DEC-06`)

- **Business Purpose**: Mutates the authenticated customer's single account-level Redis cart (`cart:account:{customer_id}`) across Web, Android, and iOS without locking database rows or reserving stock.
- **Actor**: Authenticated Customer (`user_id` derived strictly from verified Keycloak JWT `sub`; never from request body or URL).
- **HTTP Method & Path**: `POST /api/v1/automotive/operations/cart/items` (Visibility: CUSTOMER)
- **Request Headers**: `Authorization: Bearer {jwt}`, `X-Correlation-ID: {uuid}`, `Content-Type: application/json`
- **Request Body**:
  ```json
  {
    "expected_version": 4,
    "mutation_id": "mut-9f8e7d6c-5b4a-4321-8765-0123456789ab",
    "operation": "UPSERT_QUANTITY",
    "store_id": "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d",
    "item_type": "PHYSICAL_PRODUCT",
    "item_id": "8a3e7b1a-4d2c-4b5a-9f8e-1b2c3d4e5f6a",
    "quantity": 4
  }
  ```
- **Response**: `200 OK` (or `409 CART_VERSION_CONFLICT` with current `version` if `expected_version` is stale)
  ```json
  {
    "cart_id": "7b8c9d0e-1f2a-3b4c-5d6e-7f8a9b0c1d2e",
    "version": 5,
    "items_count": 4,
    "advisory_subtotal_cents": 59996
  }
  ```
- **Atomic Redis Lua Algorithm**:
  1. Check `cart:mut:{customer_id}:{mutation_id}`: if present, return persisted response immediately without repeating mutation.
  2. Initialize `cart:account:{customer_id}` atomically via `SET NX` (`version = 0`) if absent.
  3. Check `cart:switch-lock:{customer_id}` and `cart:checkout-lock:{customer_id}` (with PostgreSQL `cart_switch_fences` / `checkout_attempt` fallback when absent): if switch fence active, abort with `409 STORE_SWITCH_IN_PROGRESS`; if target `(store_id, item_type, item_id)` is in `locked_keys`, abort with `409 CART_LINE_LOCKED_BY_ACTIVE_CHECKOUT`.
  4. Upsert or remove `(item_type, item_id)` within the cart's single `store_id`: verify via `identity-access` (`ACT-IDN-004`) that the resolved application `customer_id` has an active `preferred_store_id` matching `store_id` and no unresolved switch attempt (`503` fail-closed if `identity-access` unavailable; `409 PREFERRED_STORE_REQUIRED` / `409 PREFERRED_STORE_INACTIVE` / `409 STORE_SWITCH_IN_PROGRESS`); also check Redis `cart:switch-lock:{customer_id}` and PostgreSQL `cart_switch_fences` (`uq_active_cart_switch_fence`, rehydrating Redis on eviction/expiry); if cart is populated with a different `store_id`, reject with `409 STORE_MISMATCH_CONFIRM_RESET`; if `item_type = 'SERVICE'` and `selected_vehicle` is missing, reject with `422 VEHICLE_REQUIRED_FOR_SERVICE`, or if a different vehicle is supplied, reject with `409 MULTIPLE_VEHICLES_NOT_SUPPORTED` (`P5-DEC-02`, `P5-DEC-03`).
  5. **Store Switch (`POST /api/v1/automotive/operations/cart/switch-store`) & Shared Coordination (`P11-DEC-04`, `P11-DEC-21`)**: Coordinated with `identity-access` (`ACT-IDN-010`). Acquires PostgreSQL `ao-cart-coord:{customer_id}` advisory lock + `cart_coordination_state` (`FOR UPDATE`) to serialize against `POST /checkout/sessions` (`409 CART_LINE_LOCKED_BY_ACTIVE_CHECKOUT` if `CHECKOUT` owns cart), claims `cart_switch_fences` (`fence_phase = 'FENCE_CLAIMED'`, `target_cart_generation = prev_generation + 1`) in PG TX1, then executes Redis Lua: checks `cart:switch-receipt:{customer_id}:{operation_id}` (idempotent replay), verifies `cart.generation < target_cart_generation` (preventing stale retries from clearing newer cart items), verifies `cart.version == expected_cart_version` (`409 CART_VERSION_CONFLICT`), verifies `confirm_clear: true` if populated (`409 STORE_MISMATCH_CONFIRM_RESET`), sets `cart:switch-lock:{customer_id}` (`fencing_token`), clears items, sets `store_id = new_store_id`, advances `generation = target_cart_generation`, increments `version`, writes `cart:switch-receipt:{customer_id}:{operation_id}` + `cart:mut:{customer_id}:{operation_id}`, and emits `CART_UPDATED`. PG TX2 durably records `fence_phase = 'CART_RESET_APPLIED'` (`cart_version_before`, `cart_version_after`, `cart_reset_applied_at`). Companion endpoints `POST .../cart/switch-store/{operationId}/abort` (token-fenced abort/reconciliation) and `DELETE .../cart/switch-lock` (token-fenced release under `ao-cart-coord:{customer_id}`) reject stale workers (`409 STALE_FENCING_TOKEN`). Historical orders, entitlements, and invoices remain bound to their original `store_id`.
  6. Increment `version`, refresh `EX 604800` (7-day TTL), record result in `cart:mut:{customer_id}:{mutation_id}` (TTL 24h), and publish lightweight `CART_UPDATED` signal to Redis Pub/Sub `sse:cart:user-updates`.
- **Frontend Retry Rules**: Non-conflicting additive updates may retry _after_ refreshing `GET /cart`; destructive/ambiguous mutations (`REMOVE_LINE`, `SET_QUANTITY` on a line edited by another device) must not blindly replay without user confirmation.
- **SLO Target**: p95 < 25 ms, Availability 99.95%.

#### ACT-OPS-018: Merge Guest Cart into User Cart (`RETIRED_IN_V1 — P4-DEC-01`)

- **Status**: **RETIRED IN V1** (`P4-DEC-01`: customers must authenticate before adding items; no guest carts or anonymous merge flows exist in V1; activity ID preserved without renumbering).

#### ACT-OPS-019: Revalidate Cart & Targeted SSE Stream (`GET /events/stream` — `P4-DEC-07`, `P4-DEC-08`)

- **REST Validation**: `POST /api/v1/automotive/operations/cart/validate` reads `cart:account:{customer_id}`, batch-checks `automotive-product` (`/catalog/prices:batch` & `/inventory/balances:batch`), and returns advisory per-line status without mutating requested quantities.
- **Targeted SSE Stream**: `GET /api/v1/automotive/operations/events/stream` (authenticated via JWT; max 5 concurrent streams/`customer_id`, 15–30s heartbeat). Each `automotive-operations` pod maintains in-memory active-subscription inverted indexes scoped to the customer's selected `store_id`: `customer_id` (`CART_UPDATED`, `CHECKOUT_STATUS_CHANGED`, `PAYMENT_STATUS_CHANGED`, `ORDER_STATUS_CHANGED` — **never emitting Stripe `client_secret` or sensitive provider tokens**, with REST `GET /checkout/sessions/{attemptId}` as authoritative recovery), `(store_id, physical_product_id)` (`INVENTORY_AVAILABILITY_CHANGED`), `physical_product_id` (`PHYSICAL_PRODUCT_PRICE_CHANGED`), `(store_id, service_id)` (`STORE_SERVICE_PRICE_CHANGED`), and `(store_id, date_window, duration_minutes)` (`SERVICE_SLOT_AVAILABILITY_CHANGED`, `P5-DEC-09`). Pods receive `tirestore.events` via ephemeral per-pod exclusive RabbitMQ queues (no per-product queues/topics, no competing-consumer SSE miss) and `CART_UPDATED` via Redis Pub/Sub `sse:cart:user-updates`, coalescing high-frequency changes (250–500ms).
  - _Cross-Replica Subscription Consistency_: When `CART_UPDATED {customer_id, version}` arrives on Pod B from a mutation on Pod A, Pod B checks its local `customer_id -> Set<SseEmitter>` index: if `0` local emitters exist, it ignores the message; if `>= 1` local emitters exist and `version > applied_cart_version[customer_id]`, Pod B reads the authoritative `cart:account:{customer_id}` from Redis, diffs its item keys to refresh its local `(store_id, physical_product_id)` / `physical_product_id` / `(store_id, service_id)` inverted indexes, updates `applied_cart_version[customer_id]`, and emits `CART_UPDATED`. Out-of-order Pub/Sub messages (`version <= applied_cart_version`) are ignored. Missed Redis Pub/Sub messages are recovered on SSE reconnect (`Last-Event-ID`, rebuilding local inverted indexes from Redis) and client focus (`GET /cart` + `POST /cart/validate`); disconnect/timeout/JWT expiry removes all emitter entries from all four local indexes.

#### ACT-OPS-002: Create / Enter Single-Store Unified Checkout (`P5-DEC-02`, `P5-DEC-03`, `P5-DEC-07`, `P5-DEC-08`)

- **Business Purpose**: Validates the authenticated account's single-store cart, single-vehicle service constraint, store-supplied materials, and optional appointment slot; creates one `checkout_attempt` + one `orders` record; and acquires both the single-store `stock_reservation_group` and `store-management` bay+appointment hold sharing one **10-minute** `expires_at`. _(Supersedes Part 4 multi-store checkout and `COR-DIR-04`.)_
- **HTTP Method & Path**: `POST /api/v1/automotive/operations/checkout/sessions` (Visibility: CUSTOMER)
- **Request Headers**: `Idempotency-Key: {uuid}`, `Authorization: Bearer {jwt}`
- **Request Body**:
  ```json
  {
    "cart_id": "7b8c9d0e-1f2a-3b4c-5d6e-7f8a9b0c1d2e",
    "cart_version": 6,
    "store_id": "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d",
    "approved_total_cents": 67996,
    "appointment_selection": {
      "mode": "SCHEDULE_NOW",
      "scheduled_start": "2026-11-28T15:00:00Z",
      "scheduled_end": "2026-11-28T16:45:00Z"
    }
  }
  ```
- **Response**: `201 Created` (or `200 OK` on refresh/replay of active attempt; `202 Accepted` with `status_url` when async Saga confirmation is in progress; never exposes `bay_number`)
  ```json
  {
    "order_id": "ord-20261127-0091",
    "checkout_attempt_id": "att-8877-6655",
    "store_id": "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d",
    "reservation_group_id": "grp-9988-7766-5544-33221100aabb",
    "appointment_id": "apt-1122-3344",
    "bay_reservation_id": "bayres-5566-7788",
    "status": "RESOURCES_HELD",
    "status_url": "/api/v1/automotive/operations/checkout/sessions/att-8877-6655",
    "expires_at": "2026-11-27T21:00:00Z"
  }
  ```
- **Authoritative 10-Step Checkout Sequence**:
  1. *Atomic Cart Version Freeze & Line Lock*: Lua `CHECKOUT_FREEZE_AND_LOCK` verifies `cart.version == request.cart_version` (else `409 CART_VERSION_CONFLICT`), verifies `cart.store_id == request.store_id` and no `cart:switch-lock:{customer_id}` (plus PG `cart_switch_fences` check in TX), sets `cart:checkout-lock:{customer_id}` (`900s` cache; PG `checkout_attempt` authoritative), and returns the frozen snapshot.
  2. *Single-Store, Single-Vehicle & Store-Offering Validation*: Verifies all items belong to `store_id`, any `SERVICE` lines share one `selected_vehicle` (if `customer_garage_vehicle_id` is supplied, verifies ownership), and `store-management` (`GET /stores/{id}/services`) confirms the store offers all requested services.
  3. *Authoritative Price, Fitment & Explicit Cart-Required Product Check (`P8-DEC-03`)*: Calls `automotive-product` (`POST /catalog/prices:batch` & required-product/fitment validation). If any service has `requires_store_materials = TRUE`, verifies `appointment_selection.mode = 'SCHEDULE_NOW'` (`SCHEDULE_LATER` rejected with `422 APPOINTMENT_REQUIRED_FOR_PARTS_SERVICE`), verifies the cart **already contains** the required compatible physical products in sufficient quantities (never auto-inserting or charging unpurchased supplies; missing/insufficient products reject with `422 REQUIRED_PRODUCT_MISSING_IN_CART` identifying the affected service), records `order_service_product_allocations` (preventing double-counting), and checks `approved_total_cents` (`409 CHECKOUT_VALIDATION_FAILED` on price/status mismatch, releasing Redis lock).
  4. *Persist `checkout_attempt` & `orders`*: Inserts `checkout_attempt` (`expires_at = clock_timestamp() + INTERVAL '10 minutes'`, `locked_keys`, `checkout_fencing_token`), `orders`, `order_items`, and `checkout_saga_instance` (`idx_uk_active_checkout_customer` prevents concurrent checkouts).
  5. *Atomic Single-Store Stock Hold*: Calls `automotive-product` `POST /inventory/reservations` (`store_id`, deduplicated physical + service-material lines, `expires_at`). On failure, marks `checkout_attempt = FAILED` and unlocks Redis.
  6. *Atomic Bay + Appointment Hold (Merged `store-management` :8098)*: When appointment scheduling is required, calls `store-management` `POST /bays/reservations` passing the **same** `expires_at`. If bay hold fails (`409 BAY_SLOT_UNAVAILABLE`), **compensates** `DELETE /inventory/reservations/{groupId}` on `automotive-product`, marks `checkout_attempt = FAILED`, unlocks Redis, and returns `409`.
  7. *Payment & Confirmation (Part 6 Saga)*: Authorizes one customer payment, confirms `POST /inventory/reservations/{groupId}/confirm` and `POST /bays/reservations/{bayResId}/confirm` before `expires_at`, captures payment, confirms order, and completes fenced `CHECKOUT_COMPLETE_CLEANUP`.
  8. *Refresh, Expiry & Stale Callbacks*: `GET /checkout/sessions/{attemptId}` returns existing `expires_at` (no extension). On 10m timeout without authorization, both holds expire (`EXPIRED`) and `checkout_attempt` transitions to `EXPIRED_UNAUTHORIZED` + unlocks Redis. Late async completion after `AUTHORIZED`/`SETTLED` uses PostgreSQL `locked_keys` + `fencing_token` to clean only purchased lines while preserving newer cart additions. | SLO: < 120 ms.

#### Part 5 Worked Examples (22 End-to-End Scenarios — `P5-DEC-01`–`P5-DEC-11`)
1. **Select Store A on Entry**: Authenticated customer chooses Store A (`S1`) via `GET /stores/nearby`; catalog/services filter to `S1` (`ATP > 0` and offered services only; no nearest-store auto-selection).
2. **Add Product from Store B Rejected**: Cart has `store_id = S1` (`version=1`); `POST /cart/items` with `store_id = S2` returns `409 STORE_MISMATCH_CONFIRM_RESET`.
3. **Confirm Store Switch & Cart Reset**: Customer confirms switch; `POST /cart/switch-store` (`expected_version=1`, `new_store_id=S2`, `confirm_clear=true`) atomically clears items, sets `store_id=S2`, increments `version=2` (blocked with `409` if checkout is active).
4. **Two Devices Conflicting Store/Cart Edits**: Laptop & Phone both read `version=5` at `S1`. Laptop adds item (`version=6`); Phone sends `expected_version=5` (or switches to `S2` with `expected_version=5`) → receives `409 CART_VERSION_CONFLICT` (`current_version=6`), refreshes `GET /cart` via `CART_UPDATED` SSE, and retries with `expected_version=6`.
5. **Physical-Only Cart (No Vehicle Required)**: Customer adds 4 tires (`P_TIRE`) at `S1` without `selected_vehicle` → succeeds (`version=1`).
6. **Add First Service & Select One Vehicle**: Customer adds `INSTALL_4_WHEELS` with `selected_vehicle` (2022 Toyota RAV4 XLE, optionally from `customer_garage_vehicles`) → cart stores `selected_vehicle` (`version=2`).
7. **Add Service for Second Vehicle Rejected**: Customer attempts to add `OIL_CHANGE` with a 2020 Honda Civic → rejected with `409 MULTIPLE_VEHICLES_NOT_SUPPORTED` (must use a separate checkout).
8. **Three Services in One Appointment**: Customer adds `OIL_CHANGE` (30m) + `BRAKE_SERVICE` (60m) + `TIRE_ROTATION` (20m) for one vehicle at `S1`; `store-management` computes `110m + 15m buffer = 125m` sequentially in one auto-selected bay (no bay number exposed).
9. **Unavailable Store-Supplied Parts**: `BRAKE_SERVICE` (`requires_store_materials = TRUE`) resolves compatible front brake pads (`P_PAD`) for the RAV4, but `S1` has `ATP=0` → checkout fails closed with `409 INSUFFICIENT_STOCK` (no customer-supplied parts fallback).
10. **Material-Free Service with `SCHEDULE_LATER`**: `TIRE_ROTATION` (`requires_store_materials = FALSE`) is purchased with `appointment_selection.mode = 'SCHEDULE_LATER'` → no bay hold or parts reservation created; `order_items.booking_status = 'ENTITLED_UNSCHEDULED'` (never marked `PARTIALLY_FULFILLED`).
11. **Stock Availability Changes While Viewing Cart**: `InventoryAvailabilityChangedEvent` for `(S1, P_TIRE)` routes via `tirestore.events` to each `automotive-operations` pod's `(S1, P_TIRE)` SSE index, notifying active viewers (`GET /events/stream`).
12. **Appointment Slot Occupied While Browsing**: Another customer books `10:00` at `S1`; `store-management` emits `ServiceSlotAvailabilityChangedEvent` (`slot.availability.changed`), invalidating `(S1, 2026-11-28, 125m)` SSE subscribers so the UI refreshes `GET /stores/{id}/appointments/availability`.
13. **Two Customers Compete for Last Bay Interval**: Both call `POST /bays/reservations` for `10:00–11:30` when 1 bay is free; PostgreSQL `EXCLUDE USING GIST` commits Customer A and rejects Customer B (`23P01` → `409 BAY_SLOT_UNAVAILABLE`).
14. **Checkout Reserves Multiple Physical Products + Service Supplies**: Customer buys 4 tires + `INSTALL_4_WHEELS` (4 store valve stems) + `OIL_CHANGE` (oil + filter). `POST /inventory/reservations` atomically holds all 3 physical SKUs at `S1` in `stock_reservation_group` without double-reserving customer-purchased tires.
15. **Bay Hold Fails After Stock Reserved**: `POST /inventory/reservations` holds stock (`grp-1`), then `POST /bays/reservations` returns `409 BAY_SLOT_UNAVAILABLE` → `automotive-operations` compensates `DELETE /inventory/reservations/grp-1`, marks `checkout_attempt = FAILED`, and unlocks Redis cart lines.
16. **Checkout Succeeds with Stock + Bay Confirmed**: Payment succeeds at `T0+6m`; `POST /inventory/reservations/grp-1/confirm` (`ALLOCATED`) and `POST /bays/reservations/bayres-1/confirm` (`CONFIRMED`) both commit before `T0+10m`; `CHECKOUT_COMPLETE_CLEANUP` cleans purchased lines.
17. **10-Minute Expiry Without Payment**: At `T0+10m`, `ReservationJanitorJob` and `BayReservationJanitorJob` (or in-TX expired-hold retirement) transition both stock and bay holds to `EXPIRED` (`checkout_attempt = EXPIRED_UNAUTHORIZED`), releasing Redis lock without losing cart items.
18. **Payment Authorized Just Before Expiry, Async Completion After**: Payment authorizes at `T0+9m45s`, stock+bay confirm before `T0+10m`, and webhook completes `SETTLED -> COMPLETED` at `T0+10m20s` using PostgreSQL `locked_keys` + `fencing_token` while preserving an unrelated wiper added at `T0+5m`.
19. **Unexpected Store Closure Affects Confirmed Appointment**: Admin triggers `ACT-STR-012` emergency closure for `2026-11-28`; `store-management` flags affected `CONFIRMED` appointments (`closure_review_required = TRUE`) and emits `StoreClosureImpactedAppointmentsEvent` for staff review and customer notification (never silently deleted/refunded).
20. **Partial Physical Fulfillment While Service Remains Scheduled**: Customer picks up 2 of 4 tires (`PARTIALLY_FULFILLED` on physical line) while `INSTALL_4_WHEELS` remains `SCHEDULED` (`CONFIRMED` appointment) under the same single-store order.
21. **Concurrent Appointment Cancel & Reschedule**: `POST /appointments/{id}/cancel` and `/reschedule` execute in single local ACID transactions inside `store-management` using optimistic `version` checks and non-destructive status transitions (`CANCELLED` / `RESCHEDULED`).
22. **Redis Lock Eviction, SSE Reconnect & Stale Callback Recovery**: Redis evicts `cart:checkout-lock:{customer_id}` while `checkout_attempt` is `AUTHORIZED`; `ACT-OPS-017` falls back to PostgreSQL `idx_uk_active_checkout_customer`, rehydrates the lock, and rejects locked-line edits (`409`); SSE reconnects with `Last-Event-ID` + `GET /cart` + `POST /cart/validate`; stale callback with old `fencing_token` is ignored as a no-op.

#### ACT-OPS-003: Authorize Payment & Execute Checkout Confirmation (`P6-DEC-01`, `P6-DEC-02`, `P6-DEC-08`)

> **Webhook Route Consolidation (`CHK-18`, `P6-DEC-07`)**: The duplicate `/checkout/webhook` route is **retired**. Stripe webhook ingestion is consolidated exclusively into **`ACT-OPS-008` (`POST /api/v1/automotive/operations/payments/webhook`)**.

- **Business Purpose**: Initiates manual-capture Stripe `PaymentIntent` (`capture_method=manual`, V1 card / Apple Pay / Google Pay only) for `RESOURCES_HELD` checkout attempts, returns `202 Accepted` (or `requires_action` client-secret handoff for 3DS) while async confirmation runs, and executes **Authorize $\to$ Confirm Stock & Bay before `expires_at` $\to$ Capture Payment $\to$ Issue Invoice & Mark Order `PAID`**.
- **HTTP Method & Path**: `POST /api/v1/automotive/operations/checkout/sessions/{attemptId}/authorize` (Visibility: CUSTOMER, `Idempotency-Key` required)
- **Status Retrieval**: `GET /api/v1/automotive/operations/checkout/sessions/{attemptId}` returns authoritative `checkout_attempt.status`, `payment_records.status`, `orders.status`, and `expires_at` (for reconnect/refresh recovery).
- **SLO Target**: p95 < 180 ms (initial authorization handoff; async confirmation via `202 Accepted` + SSE + REST polling).

#### ACT-OPS-005: Compensate / Cancel Checkout Session

- **Business Purpose**: Compensates downstream holds (`DELETE /inventory/reservations/{groupId}`, `DELETE /bays/reservations/{bayResId}`), voids uncaptured `PaymentIntent` (`POST /v1/payment_intents/{id}/cancel`), marks `checkout_attempt = CANCELLED`, and unlocks Redis cart lines without deleting items.
- **HTTP Method & Path**: `POST /api/v1/automotive/operations/checkout/sessions/{attemptId}/cancel` (Visibility: CUSTOMER / SAGA)
- **SLO Target**: p95 < 90 ms.

#### ACT-OPS-006: Reconcile Stale Checkout Sagas & Uncertain Payments

- **Business Purpose**: Background daemons (`CheckoutSagaRecoveryJob` every 60s on `checkout_saga_instance` / `checkout_saga_step`; `PaymentReconciliationWorker` with bounded exponential backoff 1m, 5m, 15m on `payment_operations` / `payment_records`) that reconcile `UNKNOWN`, `CAPTURE_UNCERTAIN`, `REFUND_UNCERTAIN`, and `RECOVERY_REQUIRED` outcomes using original `operation_id` and `stripe_idempotency_key` before compensating or escalating to `MANUAL_RECONCILIATION_REQUIRED`.
- **Endpoint**: `NO HTTP ENDPOINT` (Internal Background Daemons, `SELECT FOR UPDATE SKIP LOCKED`).

---

### 3.2 Module 2: Order & Commercial Fulfillment Module

#### ACT-OPS-001: Create Draft Order & Calculate Total

- **HTTP Route**: `POST /api/v1/automotive/operations/orders/draft` (Visibility: CUSTOMER)
- **Summary**: Creates draft order; calculates integer-cent `total_amount_cents = subtotal_cents - discount_cents + tax_cents + fee_cents` and immutable line snapshots. | SLO: < 60 ms.

#### ACT-OPS-004: Get Order Commercial Details & Invoice

- **HTTP Route**: `GET /api/v1/automotive/operations/orders/{id}` (Visibility: CUSTOMER / STAFF)
- **Summary**: Returns order line items, `payment_records.status`, `order_invoices` snapshot, fulfillment counters, and appointment reference. | SLO: < 30 ms.

#### ACT-OPS-007: Cancel Order & Process Guarded Refund (`P6-DEC-06`, `CHK-07`)

- **HTTP Route**: `POST /api/v1/automotive/operations/orders/{id}/cancel` (Visibility: CUSTOMER / STAFF, `Idempotency-Key` required)
- **Serialized Refund-Claim Protocol**:
  1. **TX1 (Atomic Balance Claim)**: Lock `payment_records WHERE order_id = :order_id FOR UPDATE`, replay if `idempotency_key` already exists, verify `requested_amount_cents <= captured_amount_cents - refunded_amount_cents - pending_refund_cents` (else `409 REFUND_EXCEEDS_CAPTURED_BALANCE`), increment `pending_refund_cents += approved_amount_cents`, insert `payment_refunds` (`PENDING`), and `COMMIT`.
  2. **Provider Call (Outside TX1)**: Call Stripe `POST /v1/refunds` with `Idempotency-Key: :idempotency_key`, valid `stripe_reason` (`requested_by_customer`, `duplicate`, `fraudulent`, or `NULL`), and `metadata[internal_reason_code]`.
  3. **TX2 (Outcome / Uncertainty)**: On success, move `pending_refund_cents` $\to$ `refunded_amount_cents` (`SUCCEEDED`); on definitive rejection, release `pending_refund_cents` (`FAILED`); on timeout/5xx, set `REFUND_UNCERTAIN` keeping `pending_refund_cents` reserved until `PaymentReconciliationWorker` resolves via `stripe_idempotency_key`. | SLO: < 150 ms.

#### ACT-OPS-008: Single Authoritative Stripe Webhook Endpoint (`P6-DEC-07`, `CHK-18`)

- **HTTP Route**: `POST /api/v1/automotive/operations/payments/webhook` (Visibility: INTERNAL / STRIPE)
- **Crash-Safe Two-Stage + Fenced Pipeline**:
  1. **Pre-TX Signature Check**: Read raw HTTP request body bytes and verify `Stripe-Signature` HMAC using the webhook signing secret (reject invalid signatures with `400`/`401` before any DB write).
  2. **TX1 (Durable Receipt & Dedupe)**: `INSERT INTO automotive_operations.payment_webhook_events (stripe_event_id, event_type, stripe_payment_intent_id, payload, processing_status) VALUES (..., 'RECEIVED') ON CONFLICT (stripe_event_id) DO NOTHING`. If already `PROCESSED` or `IGNORED_DUPLICATE`, return `200 OK` immediately. (If TX1 fails to persist, return `500` so Stripe retries.)
  3. **TX2 (Fenced Worker Claim & Monotonic Business Transition)**: Atomically claim `WHERE stripe_event_id = :id AND (processing_status IN ('RECEIVED', 'FAILED') OR (processing_status = 'PROCESSING' AND lease_expires_at < clock_timestamp()))` setting `processing_status = 'PROCESSING'`, `lease_owner = :worker_id`, `lease_expires_at = clock_timestamp() + INTERVAL '60s'`. Lock `checkout_attempt` $\to$ `orders` $\to$ `payment_records` (`FOR UPDATE`), apply monotonic state transition (ignoring out-of-order stale events as `IGNORED_DUPLICATE`), and update `processing_status = 'PROCESSED'`, `processed_at = clock_timestamp()`, `lease_owner = NULL` in the same TX; return `200 OK`.
  4. **Crash Recovery**: If a pod crashes after TX1 or mid-TX2 (rolling back TX2), `PaymentReconciliationWorker` sweeps `WHERE processing_status IN ('RECEIVED', 'FAILED') OR (processing_status = 'PROCESSING' AND lease_expires_at < clock_timestamp())` with bounded retries. | SLO: < 80 ms.

#### ACT-OPS-009: Query Customer Order History

- **HTTP Route**: `GET /api/v1/automotive/operations/orders/customer/{id}` (Visibility: CUSTOMER)
- **Summary**: Paginated order history for customer account portal. | SLO: < 40 ms.

#### ACT-OPS-015: Issue Customer Pickup Handover PIN (`CHK-21`, `P8-DEC-06`)

- **HTTP Route**: `POST /api/v1/automotive/operations/orders/{id}/pickup-pin` (Visibility: INTERNAL / CUSTOMER)
- **Summary**: Generates 6-digit PIN, stores keyed HMAC-SHA256 (`pin_hmac` + `pin_salt`) in `order_pickup_handovers` with 15m TTL, max 5 attempts, and unique `handover_operation_id`. | SLO: < 50 ms.

#### ACT-OPS-016: Verify In-Store Pickup Handover PIN (`CHK-22`, `P8-DEC-06`)

- **HTTP Route**: `POST /api/v1/automotive/operations/fulfillment/verify-pin` (Visibility: STAFF)
- **Summary**: Rate-limited; **TX1** verifies `pin_hmac` and atomically persists `order_pickup_handovers` (`ACTIVE -> FULFILLMENT_PENDING`, `used_at = clock_timestamp()`); calls `ACT-PRD-031` with `handover_operation_id`; **TX2** marks `FULFILLED` (or `FULFILLMENT_UNCERTAIN` on timeout for reconciliation with the exact same `handover_operation_id` so stock is never deducted twice). | SLO: < 55 ms.

#### ACT-OPS-020: Initiate Walk-In Work Order

- **HTTP Route**: `POST /api/v1/automotive/operations/orders/walk-in` (Visibility: STAFF)
- **Summary**: Opens an in-store `work_orders` + `work_order_services` visit for drive-in customers without online orders. | SLO: < 75 ms.

---

### 3.3 Module 3: Work Order & Workshop Execution Module (`P8-DEC-01`–`P8-DEC-08`)

#### ACT-OPS-010: Create Work Order Visit (`CHK-23`, `P8-DEC-01`)

- **HTTP Route**: `POST /api/v1/automotive/operations/work-orders` (Visibility: STAFF / INTERNAL)
- **Summary**: Idempotently creates `work_orders` (`UNIQUE (appointment_id)` / `visit_id`) and 1 `work_order_services` (`PENDING`) per purchased service unit (`UNIQUE (entitlement_id)`). | SLO: < 80 ms.

#### ACT-OPS-011: Assign / Reassign One Employee to Work-Order Service (`P8-DEC-07`)

- **HTTP Route**: `POST /api/v1/automotive/operations/work-orders/{id}/services/{serviceId}/assign` (Visibility: MANAGER)
- **Summary**: Store-scoped manager assigns or reassigns `employee_id` on `work_order_services` (`version`-checked; no employee calendar/auto-scheduling). | SLO: < 45 ms.

#### ACT-OPS-012: Start Assigned Work-Order Service (`P8-DEC-02`, `P8-DEC-07`)

- **HTTP Route**: `POST /api/v1/automotive/operations/work-orders/{id}/services/{serviceId}/start` (Visibility: EMPLOYEE)
- **Summary**: Acquires locks in canonical order (`work_orders FOR UPDATE` $\to$ `work_order_services FOR UPDATE` $\to$ `service_entitlements FOR UPDATE`), transitions `work_order_services` `PENDING -> IN_PROGRESS` (and `service_entitlements` `SCHEDULED -> IN_PROGRESS`), and recomputes parent `work_orders.status` while holding the parent lock. No pause/block actions in V1. | SLO: < 50 ms.

#### ACT-OPS-013: View Work Order & Service Progress (`P8-DEC-07`)

- **HTTP Route**: `GET /api/v1/automotive/operations/work-orders/{id}` (Visibility: CUSTOMER / EMPLOYEE / MANAGER)
- **Summary**: Store-scoped read of `work_orders` and `work_order_services` (customers view progress only; employees view assigned services; managers view store work orders). | SLO: < 40 ms.

#### ACT-OPS-014: Complete Work-Order Service & Redeem Entitlement Locally (`P8-DEC-04`, `P8-DEC-08`)

- **HTTP Route**: `POST /api/v1/automotive/operations/work-orders/{id}/services/{serviceId}/complete` (Visibility: EMPLOYEE)
- **Summary**: In one local PostgreSQL TX, acquires locks in canonical parent-first order (`work_orders FOR UPDATE` $\to$ `work_order_services FOR UPDATE` $\to$ `service_entitlements FOR UPDATE`), replays idempotently if `completion_operation_id` matches, transitions `work_order_services` `IN_PROGRESS -> COMPLETED`, redeems `service_entitlements` (`REDEEMED`, `redeemed_at IS NULL` guard), recomputes parent `work_orders.status` while holding `work_orders FOR UPDATE`, and emits `WorkOrderServiceCompletedEvent` (plus `WorkOrderCompletedEvent` when all services complete, triggering `store-management` `IN_SERVICE -> COMPLETED`). | SLO: < 90 ms.

#### ACT-OPS-021 & ACT-OPS-022: Supplemental Repair Quotes (`DEFERRED_BY_OWNER_V1`)

- **Status**: **`DEFERRED_BY_OWNER_V1`** (`P8-DEC-01`, `P8-DEC-02`, `CHK-25`). Activity IDs preserved; supplemental repair quote billing and `work_order_tasks` are excluded from V1 simplified workshop execution.

---

### 3.4 Payment Lifecycle, Stripe Capabilities, Recovery Scenarios & Transaction Boundaries (`P6-DEC-01`–`P6-DEC-08`)

1. **Stripe Manual-Capture Constraints & V1 Payment-Method Policy (`P6-DEC-01`)**:
   - Online checkout uses Stripe `PaymentIntent` with `capture_method=manual` (`requires_payment_method` $\to$ `requires_action` [3DS] $\to$ `requires_capture` $\to$ `succeeded` | `canceled`).
   - **V1 Payment-Method Restriction**: Because `P6-DEC-01` requires separate authorization and capture, V1 online checkout is restricted to **cards and Apple Pay / Google Pay card wallets** supporting `capture_method=manual`. Single-message/instant-debit methods that do not support separate authorize-then-capture are excluded in V1.
   - **Provider Windows vs. 10-Minute Checkout Deadline (`P6-DEC-04`, `INV-11`)**: Card-network authorization holds typically remain valid for ~7 days (Visa 5–7 days), and Stripe retains `Idempotency-Key` results for at least **24 hours**. Neither is an application hold timer: `checkout_attempt.expires_at` (`T0 + 10m`) is the single authoritative deadline shared with `automotive-product` and `store-management` and is **never extended** on refresh, retry, 3DS redirect, or delayed webhook.
   - **Late 3DS / Post-Expiry Authorization**: If customer 3DS completes after `expires_at` (e.g., 10:11:00 vs. 10:10:00), expired stock/bay holds are **never** confirmed or silently reused. `ACT-OPS-008` / `CheckoutSagaRecoveryJob` voids an uncaptured `requires_capture` intent via `POST /v1/payment_intents/{id}/cancel` (never `/v1/refunds` on uncaptured intents), or issues `/v1/refunds` (with `stripe_reason = 'requested_by_customer'` or `NULL` and `internal_reason_code = 'EXPIRED_HOLD_POST_CAPTURE'`) if auto-captured, and offers a fresh checkout attempt.
2. **Checkout Recovery & Concurrency Scenarios (A–N)**:
   - **A (Insufficient stock)**: All reservation lines roll back; no bay hold or payment authorization begins; structured `409 INSUFFICIENT_STOCK` returned.
   - **B (Bay reservation fails)**: `DELETE /inventory/reservations/{groupId}` releases stock idempotently; cart preserved; updated slots returned; no payment authorization.
   - **C (Authorization declined)**: `payment_records = AUTHORIZATION_DECLINED`; stock and bay holds released; cart preserved; safe decline response returned.
   - **D (Auth succeeds, bay confirm times out)**: Persist `UNKNOWN` / `RECOVERY_REQUIRED` on `checkout_saga_step`; reconcile with `store-management` using original `operation_id` (never assume timeout = failure); do not capture until resource confirmation is known.
   - **E (10m deadline passes during 3DS)**: Expired holds cannot confirm; reconcile Stripe intent status; void (`requires_capture`) or refund (if captured); offer new checkout attempt.
   - **F (Capture succeeds, response lost)**: `PaymentReconciliationWorker` reconciles with Stripe using `stripe_payment_intent_id` / `stripe_idempotency_key`; never creates a second capture; resumes order completion.
   - **G (Capture fails after stock+bay confirm)**: Persist failure, reconcile provider outcome, compensate/cancel committed stock allocation (`POST /inventory/reservations/{groupId}/cancel`) and appointment (`POST /appointments/{id}/cancel`) so failed purchases do not strand inventory/bays.
   - **H (Duplicate webhook)**: `payment_webhook_events(stripe_event_id PK)` deduplicates durably; returns `200 OK` without duplicate transitions.
   - **I (Two devices submit concurrently)**: `idx_uk_active_checkout_customer` enforces one active checkout per `customer_id`; second device receives existing attempt or `409 ACTIVE_CHECKOUT_EXISTS` without duplicating resources.
   - **J (Partial fulfillment + later cancellation)**: Delivered/consumed quantities preserved; only remaining allocated units released; `payment_refunds` capped at `captured_amount_cents - prior_pending_or_succeeded_refunds`.
   - **K (`SCHEDULE_LATER` service)**: Material-free service completes payment with `booking_status = 'ENTITLED_UNSCHEDULED'`, zero bay hold, and never triggers `PARTIALLY_FULFILLED`.
   - **L (Crash after participant succeeds)**: `CheckoutSagaRecoveryJob` reads `checkout_saga_step`, reuses original `operation_id`, reconciles participant outcome, and resumes forward or compensates.
   - **M (Crash between Redis cleanup and PG ack)**: `CHECKOUT_COMPLETE_CLEANUP` uses PG `locked_keys` + `checkout_fencing_token` + `cart:checkout-done:{attemptId}` to remove only purchased lines without losing newer edits.
   - **N (Unsupported manual-capture method)**: Rejected at checkout/payment-method selection per V1 card/wallet constraint (`P6-DEC-01`).
   - **O (Pre-invoice compensation refund after failed checkout & captured payment)**: Customer completes 3DS after the 10-minute `expires_at` (or an exceptional capture occurs before resource confirmation completes and resources cannot be secured), so **no `order_invoices` row is issued**. Saga persists a `PRE_INVOICE_COMPENSATION` step in `checkout_saga_step` and executes TX1 locking `payment_records FOR UPDATE`, reserving `pending_refund_cents`, and inserting `payment_refunds` with `invoice_id = NULL`, `refund_scope = 'PRE_INVOICE_COMPENSATION'`, `saga_step_id`, `internal_reason_code = 'EXPIRED_HOLD_POST_CAPTURE'`, and `audit_notes`. After `POST /v1/refunds` succeeds, TX2 moves `pending_refund_cents` $\to$ `refunded_amount_cents`, marks `payment_records = 'REFUNDED'`, transitions `orders = 'CANCELLED'` / `checkout_attempt = 'EXPIRED_UNAUTHORIZED'` (or `'FAILED'`), unlocks Redis cart lines, and emits `RefundProcessedEvent` via `outbox_event` while keeping `order_invoices` unissued (immutable issued invoices elsewhere are never altered).
3. **Local ACID Transaction Boundaries (No Distributed 2PC)**:
   - `automotive-operations`: Local TXs for `checkout_attempt` + `orders` + `checkout_saga_instance`, pre-call `checkout_saga_step` / `payment_operations` intent persistence, `payment_webhook_events` ingestion + state update, `order_invoices`, and `payment_refunds`.
   - `automotive-product`: Local TXs for atomic stock-group hold, allocation confirmation, release/compensation, and store-supplied service materials.
   - `store-management`: Local TXs for atomic bay + appointment hold, GiST exclusion, confirmation, cancellation, and expiration.
   - **Crash Gaps Closed By**: Pre-call `operation_id` persistence + `CheckoutSagaRecoveryJob` + `PaymentReconciliationWorker` + Stripe `Idempotency-Key` (>=24h).

---

### 3.5 Part 8 Worked Scenarios (`P8-DEC-01`–`P8-DEC-08`, 20 Operational Cases)

1. **4 Tires + `INSTALL_4_WHEELS`**: Cart contains 4 compatible tires (`P_TIRE`) + 1 `INSTALL_4_WHEELS` for selected store/vehicle; `order_service_product_allocations` binds 4 units (`INSTALLATION_HANDOFF`), reserves 4 tires once, creates 1 `work_orders` + 1 `work_order_services`.
2. **Installation Service Without 4 Tires**: Cart has `INSTALL_4_WHEELS` without 4 tires; frontend warns immediately and `POST /checkout/sessions` rejects with `422 REQUIRED_PRODUCT_MISSING_IN_CART` (never auto-adds tires).
3. **Remove 2 Tires While Service Remains**: Reducing `P_TIRE` from 4 to 2 flags `INSTALL_4_WHEELS` as missing 2 required tires and blocks checkout until corrected.
4. **Multiple Services Requiring Overlapping Quantities**: Two services each requiring 4 tires must be backed by 8 purchased tires; `order_service_product_allocations` prevents counting the same 4 tires twice.
5. **Physical-Only Order (No Appointment)**: Buys 4 tires with no services; no vehicle required, no `work_orders` or `service_appointments` created.
6. **Product-Only Customer Pickup (`CHK-21`, `CHK-22`)**: Staff verifies HMAC-SHA256 PIN in `order_pickup_handovers` (`CONSUMED`), triggering `ACT-PRD-031` with `handover_operation_id` to decrement `quantity_allocated` and `quantity_on_hand`.
7. **Partial Physical Pickup**: Customer picks up 2 of 4 tires; `order_items.fulfilled_quantity = 2`, order becomes `PARTIALLY_FULFILLED`, 2 units remain `ALLOCATED`.
8. **Mixed Purchase (Installed + Take-Home)**: 4 tires bound via `order_service_product_allocations` (`INSTALLATION_HANDOFF`) + 2 wiper blades for pickup; fulfilled independently without double-deduction.
9. **3 Services, 3 Assigned Employees**: 1 `work_orders` row with 3 `work_order_services` rows (`employee_id = E1, E2, E3`); each employee starts/completes their own service independently.
10. **1 Employee Assigned Sequentially**: Manager assigns `E1` to all 3 `work_order_services` rows; `E1` executes them sequentially.
11. **Manager Reassigns Employee Before Start**: Manager updates `work_order_services.employee_id = E2` (`status = 'PENDING'`, `version`-checked) before `E1` starts.
12. **Two Employees Attempt Same Service Completion**: Only the currently assigned `employee_id` matching `WHERE id = :id AND employee_id = :caller AND status = 'IN_PROGRESS' AND version = :v` succeeds (`403`/`409` for any other user).
13. **Service Completion Retried**: Retry with same `completion_operation_id` / `expected_version` sees `status = 'COMPLETED'` and `redeemed_at IS NOT NULL`, replaying `200 OK` without double-redeeming.
14. **Physical Fulfillment Succeeds, Response Lost**: `ACT-PRD-031` committed `inventory_operation` for `handover_operation_id`; retry replays stored success without decrementing stock a second time.
15. **Service Completion Succeeds, Appointment Event Delayed**: `work_order_services` = `COMPLETED`, `service_entitlements` = `REDEEMED`, `work_orders` = `COMPLETED` locally; `TransactionalOutboxRelay` delivers `WorkOrderCompletedEvent` to `store-management` (`IN_SERVICE -> COMPLETED` idempotently).
16. **Partial Service Completion**: 1 of 3 services `COMPLETED` (`service_entitlements = REDEEMED`), 2 `PENDING`; parent `work_orders.status = 'PARTIALLY_COMPLETED'`, appointment stays `IN_SERVICE`.
17. **Appointment Rescheduled Before Work Starts**: `store-management` reschedules atomically (`P7-DEC-04`); allocated physical parts stay allocated, no duplicate `work_orders` created.
18. **Appointment Cancelled With Unused Paid Services**: Pre-check-in cancel transitions unstarted `work_orders` to `CANCELLED`, restores `service_entitlements` to `AVAILABLE`, and preserves allocated physical parts until commercial cancel/refund.
19. **Attempted Double Fulfillment of Physical Products**: Duplicate `ACT-PRD-031` with same `operation_id` replays idempotently; second distinct `operation_id` fails `allocated - fulfilled >= qty` (`409`).
20. **Attempted Double Redemption of Same Entitlement**: `WHERE status IN ('SCHEDULED', 'IN_PROGRESS') AND redeemed_at IS NULL` updates `0` rows on second attempt (`409 ENTITLEMENT_ALREADY_REDEEMED`).

## 4. Background Operations & Daemons

1. **`CheckoutSagaRecoveryJob`** (`ACT-OPS-006`): Runs every 60 seconds; uses `FOR UPDATE SKIP LOCKED` to inspect sagas in `IN_PROGRESS` state over 5 minutes old; queries Stripe and downstream services to resume forward or compensate.
2. **`TransactionalOutboxRelay`**: Runs every 500 ms (Part 1 default; does not guarantee delivery latency); polls `automotive_operations.outbox_event` (`status = 'PENDING'` or expired `CLAIMED` with `attempt_count < 12`) using `FOR UPDATE SKIP LOCKED` (batch 50, 60s lease); publishes to `tirestore.events` (`mandatory=true`, publisher confirms, 10s timeout); transitions to `PUBLISHED` (purged after 7 days) or `BLOCKED` after 12 claims/unroutable return. See [`events-and-projections.md`](../data-definitions/events-and-projections.md).
3. **`AbandonedCartEvaluator`**: Runs hourly; scans inactive Redis carts older than 24 hours; triggers retention reminder events.
