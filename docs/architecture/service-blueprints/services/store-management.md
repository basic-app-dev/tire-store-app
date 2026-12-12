# Microservice Architecture Specification: `store-management` (Consolidated with `appointment`)

> **Service Identity**: `store-management` (Port 8098) — *Absorbs retired standalone `appointment` (Port 8097) per `P5-DEC-01` (2026-11-27)*
> **Status**: AUTHORITATIVE PART 5 SPECIFICATION (`P5-DEC-01`–`P5-DEC-11`)
> **Primary Authority**: Store Administration (Branches, Hours, IANA Timezones, Closures, Service Offerings), Bay Scheduling (GiST `TSTZRANGE` Holds & Best-Fit Assignment), and Appointment Management (Vehicle Visits, Rescheduling, Cancellations)
> **Storage**: PostgreSQL + PostGIS (`store_management_db` / `store_management`)
> **Consolidated Modules**: 3 Substantive Modules (`Store Administration`, `Bay Scheduling`, `Appointment Management`)
> **Total Activities Owned**: 23 Activities (`ACT-STR-001`..`013` + `ACT-APT-001`..`010`)

---

## 1. Domain Boundary & Module Architecture (`P5-DEC-01`)

`store-management` governs retail branch facilities, operating calendars, bay capacity, and customer vehicle appointments in **one service-owned PostgreSQL database**. Merging `appointment` into `store-management` eliminates the cross-service bay-to-appointment transaction while preserving the distributed Checkout Saga for physical inventory (`automotive-product`) and payment (`automotive-operations`).

```text
store-management (Port 8098)
├── network/      # MODULE 1: Store Administration (ACT-STR-001..006, 012)
├── capacity/     # MODULE 2: Bay Scheduling (ACT-STR-007..011, 013)
└── appointment/  # MODULE 3: Appointment Management (ACT-APT-001..010; Part 7 entitlement redemption owner)
```

---

## 2. Business Entities & Canonical Lifecycles (`P5-DEC-05`, `P5-DEC-06`, `P5-DEC-10`)

1. `store_branches`: `id`, `store_number`, `name`, `location_geog` (`GEOGRAPHY(POINT, 4326)`), `timezone` (IANA `zone_id`), `default_visit_buffer_minutes`, `slot_increment_minutes`, `is_active`.
2. `store_operating_hours` & `store_calendar_exceptions`: Multiple opening intervals per weekday, holidays, modified hours, and emergency closures.
3. `store_service_offerings`: `(store_id, service_id, is_offered)` — operational offering only (`automotive-product.store_service_price` owns USD pricing).
4. `service_bays` & `bay_unavailability_blocks`: Active bays (all active bays at a store are interchangeable for all offered services in V1; `bay_number` is internal staff-only and never exposed to customers).
5. `service_appointments`, `appointment_services`, `bay_schedule_entries`, `appointment_reschedule_logs`, & `appointment_reminders_sent`: One appointment = one vehicle visit at one store with 1+ sequential services in one auto-selected bay.
   - **Canonical Appointment Lifecycle (`P7-DEC-03`, separate from `bay_schedule_entries`)**:
     - `HELD` (10m checkout hold only) $\to$ `BOOKED` (confirmed paid/scheduled visit; `bay_schedule_entries = CONFIRMED`) $\to$ `CHECKED_IN` $\to$ `IN_SERVICE` $\to$ `COMPLETED` (only after all `appointment_services` / Part 8 tasks resolve)
     - `HELD` $\to$ `EXPIRED` (10m timeout / in-TX retirement) or `RELEASED` (checkout cancel/compensation)
     - `BOOKED` $\to$ `CANCELLED` (pre-check-in; restores eligible unused entitlements, no auto-fee/refund) or `NO_SHOW` (staff-only; no auto-fee/redemption/refund)
   - **Bay Occupancy Lifecycle (`bay_schedule_entries`)**: `HELD`, `CONFIRMED`, `RELEASED`, `EXPIRED`, `CANCELLED`, `RESCHEDULED` (`P5-DEC-10`).

---

## 3. Module Specifications & Business Activities

### 3.1 Module 1: Store Administration
- **ACT-STR-001**: Search Nearby Stores by GPS Radius (`GET /api/v1/stores/nearby`, PostGIS `ST_DWithin` / `ST_Distance`) | Also supports explicit store discovery during mandatory customer onboarding (`P11-DEC-19`; no silent auto-selection) | SLO: < 25 ms.
- **ACT-STR-002**: Get Store Profile & Amenities (`GET /api/v1/stores/{id}`) | Authoritative store existence & `is_active` check for `identity-access` preferred-store validation (`P11-DEC-03`, `P11-DEC-19`, `P11-DEC-20`) | SLO: < 20 ms.
- **ACT-STR-003**: Query Store Operating Hours, Timezone & Calendar Exceptions (`GET /api/v1/stores/{id}/hours`) | SLO: < 20 ms.
- **ACT-STR-004**: Register New Branch Location (`POST /api/v1/stores/admin/stores`) | SLO: < 120 ms.
- **ACT-STR-005**: Update Branch Operating Intervals (`PUT /api/v1/stores/admin/stores/{id}/hours`) | SLO: < 50 ms.
- **ACT-STR-006**: Query Store Service Offerings (`GET /api/v1/stores/{id}/services`) | SLO: < 25 ms.
- **ACT-STR-012**: Emergency / Exceptional Store Closure (`POST /api/v1/stores/admin/stores/{id}/emergency-closure`) — Inserts `store_calendar_exceptions`, flags impacted `CONFIRMED` appointments (`closure_review_required = TRUE`), and emits `StoreClosureImpactedAppointmentsEvent` for staff review and customer notification (**never silently deletes or auto-refunds**). | SLO: < 60 ms.

### 3.2 Module 2: Bay Scheduling (`P5-DEC-05`, `P5-DEC-06`, `P5-DEC-08`)
- **ACT-STR-007**: Atomically Hold Bay & Appointment (`POST /api/v1/stores/bays/reservations`, INTERNAL / SAGA)
  - **Request**: `{ store_id, checkout_attempt_id, idempotency_key, expires_at, scheduled_start, scheduled_end, vehicle_snapshot, customer_id, services:[{service_id, service_code, estimated_duration_minutes}] }` (**never accepts customer-chosen `bay_id`**).
  - **Algorithm**: Claims `idempotency_key` + `canonical_request_hash`, validates `expires_at` (shared 10m deadline from `checkout_attempt`), validates operating interval & IANA DST local time, atomically retires conflicting expired `HELD` rows (`expires_at <= clock_timestamp()`), picks best-fit active bay, and inserts `service_appointments` (`HELD`) + `appointment_services` + `bay_schedule_entries` (`HELD`) in **one local PostgreSQL TX**.
  - **Response (`201 Created`)**: Returns `appointment_id`, `bay_reservation_id` (opaque hold ID), `status: "HELD"`, `expires_at` (**omits `bay_number` / `assigned_bay_id` for customer-facing payloads**).
- **ACT-STR-008**: Confirm Bay Hold & Appointment (`POST /api/v1/stores/bays/reservations/{id}/confirm`, INTERNAL / SAGA) — Guards `status = 'HELD' AND expires_at > clock_timestamp()` (`affected_rows = 1`); transitions `bay_schedule_entries` to `CONFIRMED` and `service_appointments` to `BOOKED` (or returns `409 BAY_RESERVATION_EXPIRED`).
- **ACT-STR-009**: Release Bay Hold (`DELETE /api/v1/stores/bays/reservations/{id}`, INTERNAL / SAGA) — Non-destructively transitions `HELD -> RELEASED` (retains row for audit).
- **ACT-STR-010**: `BayReservationJanitorJob` (`NO HTTP ENDPOINT`, every 60s, `SKIP LOCKED`) — Transitions expired `HELD` entries to `EXPIRED` and emits `ServiceSlotAvailabilityChangedEvent`.
- **ACT-STR-011**: Query Real-Time Bay Schedule Grid (`GET /api/v1/stores/{id}/bays/schedule`, STAFF) — Staff-only view showing `assigned_bay_id` / `bay_number` and `operational_exception_status` / `closure_review_required` flags.
- **ACT-STR-013**: Configure Store Bays & Maintenance Blocks (`POST /api/v1/stores/admin/stores/{id}/bays`, STAFF) — Manages active bays and `bay_unavailability_blocks`, triggering atomic same-time bay reassignment or `BAY_OUTAGE_REVIEW` flagging (`P7-DEC-08`).

### 3.3 Module 3: Appointment Management (`ACT-APT-001`–`010`, Consolidated into `store-management` :8098)

> **Customer Bay-ID Privacy Rule (`P5-DEC-05`)**: Customer-facing appointment APIs (`ACT-APT-001`, `003`, `004`, `005`, `008`, `010`) **never require, accept, or expose** internal `bay_id`, `assigned_bay_id`, or `bay_number`. Internal bay assignment is visible only on staff-authenticated endpoints (`ACT-STR-011`, staff view of `ACT-APT-003`/`006`/`007`).

- **ACT-APT-001**: Advisory Slot Availability Search (`GET /api/v1/stores/{storeId}/appointments/availability?date_from=...&date_to=...&duration_minutes=...`, PUBLIC / CUSTOMER) | SLO: < 45 ms.
  - **Deterministic V1 Best-Fit Scheduling Algorithm (`P5-DEC-06`, `APT-21`)**:
    1. Compute `total_duration = sum(service_durations) + store.default_visit_buffer_minutes`.
    2. Convert `[date_from, date_to]` in store IANA `timezone` to allowed UTC intervals from `store_operating_hours` and `store_calendar_exceptions`, rejecting DST nonexistent local gaps and handling DST fall-back ambiguities deterministically.
    3. Subtract `bay_unavailability_blocks` and active `bay_schedule_entries` (`HELD` with `expires_at > clock_timestamp()`, `CONFIRMED`) per active bay.
    4. Generate candidate `scheduled_start` times on `slot_increment_minutes` boundaries (e.g., 15m increments; a 90m visit starting at 10:15 occupies `[10:15, 11:45)`).
    5. Verify at least one active bay has continuous free time `[start, start + total_duration)` completely inside one allowed operating interval.
    6. At authoritative reservation (`ACT-STR-007`), select the bay with **minimal remaining-gap fragmentation** (smallest free block that fits the visit), breaking ties deterministically by `bay_number ASC, bay_id ASC`.
    7. Return available start/end times only (**no bay IDs or bay numbers**; advisory only, not a guarantee).
    - *V1 Employee Limitation*: Bay availability does **not** independently guarantee technician/employee availability; manual worker assignment is handled in Part 8.
- **ACT-APT-002**: Internal Booking Confirmation (`POST /api/v1/appointments`, INTERNAL / SAGA) | SLO: < 110 ms.
  - Consolidated into `store-management` local ACID transactions inside `ACT-STR-007` (hold) and `ACT-STR-008` (confirm). No cross-service REST call between appointment and bay scheduling.
- **ACT-APT-003**: Get Appointment Booking Details (`GET /api/v1/appointments/{id}`, CUSTOMER / STAFF) | SLO: < 25 ms.
  - Returns appointment status, store summary, vehicle snapshot, scheduled window, and services; **omits `assigned_bay_id` and `bay_number` for customer callers**.
- **ACT-APT-004**: Reschedule Service Appointment (`POST /api/v1/appointments/{id}/reschedule`, CUSTOMER / STAFF, `Idempotency-Key` + `expected_version` required) | SLO: < 120 ms.
  - Single local ACID transaction inside `store-management` (`P7-DEC-04`, `APT-11`): verifies `status = 'BOOKED'`, customer ownership, store hours/closures/DST, retires old `bay_schedule_entries` (`CONFIRMED -> RESCHEDULED`) before inserting replacement `CONFIRMED` entry, updates `service_appointments` + `appointment_reschedule_logs`, and emits `AppointmentRescheduledEvent`. Rollback on `23P01` preserves the original booking; does not touch commercial orders or allocated materials.
- **ACT-APT-005**: Cancel Customer Appointment (`POST /api/v1/appointments/{id}/cancel`, CUSTOMER [pre-check-in only] / STAFF, `expected_version` required) | SLO: < 60 ms.
  - Single local ACID transaction (`P7-DEC-05`, `APT-12`): guarded `BOOKED -> CANCELLED` (`affected_rows = 1`; `IN_SERVICE` returns `409 CANCELLATION_REQUIRES_STAFF_REVIEW`), updates `bay_schedule_entries` (`CANCELLED`) and `appointment_services` (`task_execution_status = 'CANCELLED'`), and emits `AppointmentCancelledEvent` so `automotive-operations` restores eligible unused entitlements (`SCHEDULED -> AVAILABLE`) without automatic fees or refunds.
- **ACT-APT-006**: Confirm Shop Walk-In Customer Intake (`POST /api/v1/appointments/walk-in`, STAFF) | SLO: < 70 ms.
  - Binds drive-in vehicle immediately to best-fit available service bay in one local ACID transaction.
- **ACT-APT-007**: Mark Appointment Checked-In / No-Show / Exception (`POST /api/v1/appointments/{id}/check-in`, `POST .../no-show`, `POST .../exceptions`, STAFF) | SLO: < 40 ms.
  - Guarded transitions (`BOOKED -> CHECKED_IN`, `BOOKED -> NO_SHOW` without auto-fee/redemption/refund, `IN_SERVICE -> COMPLETED` when all Part 8 tasks resolve) and `LATE_ARRIVAL_REVIEW` / `OVERRUN_REVIEW` exception flagging without displacing confirmed future bookings (`P7-DEC-08`).
- **ACT-APT-008**: Query Customer Upcoming Appointments (`GET /api/v1/appointments/customer/{customerId}`, CUSTOMER) | SLO: < 30 ms.
  - Returns customer appointments ordered by `scheduled_start`; **never exposes `assigned_bay_id` or `bay_number`**.
- **ACT-APT-009**: Dispatch Automated Appointment Reminder (`AppointmentReminderJob`, `NO HTTP ENDPOINT`, Cron every 15m)
  - Queries `BOOKED` appointments in next 24h & 2h, inserts into `appointment_reminders_sent` (`ON CONFLICT DO NOTHING`) for deduplication (`APT-13`), and dispatches SMS/email via `notification`.
- **ACT-APT-010**: Schedule `SCHEDULE_LATER` Paid Entitlement (`POST /api/v1/appointments/entitlements/schedule` [legacy alias `/redeem`], CUSTOMER) | SLO: < 120 ms.
  - **Request Headers**: `Idempotency-Key: {uuid}`, `Authorization: Bearer {jwt}`
  - **Request Body** *(no `bay_id` accepted; `entitlement_ids` verified against JWT `customer_id`, `store_id`, and `vehicle_snapshot`)*:
    ```json
    {
      "entitlement_ids": ["e1a2b3c4-1111-4000-8000-000000000001"],
      "store_id": "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d",
      "requested_slot": {
        "start_time": "2026-12-19T10:00:00Z",
        "end_time": "2026-12-19T11:00:00Z"
      }
    }
    ```
  - **Response (`201 Created` / `200 OK` replay)** *(no `bay_id` or `bay_number` exposed)*:
    ```json
    {
      "appointment_id": "apt-9988-7766",
      "scheduling_attempt_id": "att-4455-6677",
      "status": "BOOKED",
      "booking_pass_url": "/passes/apt-9988-7766"
    }
    ```
  - **Fenced Coordination Protocol (`P7-DEC-02`, `P7-DEC-07`, `APT-01`–`APT-09`)**:
    1. *Operations Claim*: `automotive-operations` persists `entitlement_scheduling_attempts` (`CLAIMED`, `operation_id`, `canonical_request_hash`) and atomically transitions eligible `service_entitlements` (`AVAILABLE -> SCHEDULING`, monotonic `fencing_generation = fencing_generation + 1`, 5m `lease_expires_at`).
    2. *Store-Management Local ACID Booking & Monotonic Fencing*: `automotive-operations` calls `store-management` internal booking (`operation_id`, `fencing_generation`, `customer_id`, `store_id`, `vehicle_snapshot`, `entitlement_ids`, `requested_slot`). Inside its local TX, `store-management` locks `entitlement_fencing_watermarks` (`FOR UPDATE`), replays if `last_operation_id = :operation_id`, rejects stale requests (`:fencing_generation <= max_fencing_generation`) with `409 STALE_FENCING_GENERATION`, advances `max_fencing_generation`, and inserts `service_appointments` (`BOOKED`), `appointment_services` (`uq_active_appt_entitlement`), `bay_schedule_entries` (`CONFIRMED`), and `AppointmentBookedEvent` outbox. *(Transactional limit: `store-management` cannot read `automotive_operations` DB in the same ACID TX; therefore `EntitlementSchedulingReconciliationJob` MUST query `store-management` by `opA` before ever allowing Attempt B to start, blocking Attempt B with `409` while `opA` is `RECOVERY_REQUIRED`.)*
    3. *Stale Attempt A (`gen=1`) vs. Newer Attempt B (`gen=2`) Worked Example*: Attempt A (`op-A`, `gen=1`) is delayed in-flight past its 5m lease. `EntitlementSchedulingReconciliationJob` queries `GET /appointments/by-operation/op-A` $\to$ `404` (confirmed not booked), releases `service_entitlements` to `AVAILABLE` (`gen=1`). Customer starts Attempt B (`op-B`, `gen=2`), which books in `store-management` setting `entitlement_fencing_watermarks.max_fencing_generation = 2`. When delayed `op-A` (`gen=1`) later arrives at `store-management`, `1 <= 2` triggers `409 STALE_FENCING_GENERATION` (and `uq_active_appt_entitlement` also blocks it), preventing any competing booking.
    4. *Reconcile & Transition to `SCHEDULED`*: On `201`/`200`, `automotive-operations` transitions `service_entitlements` to `SCHEDULED` (`current_appointment_id`, `scheduled_operation_id`) and attempt to `BOOKED`. (**`REDEEMED` occurs ONLY after Part 8 task completion**, never at booking time!)
    5. *No-Show Entitlement Reuse (`P7-DEC-08`)*: Staff invokes `POST /api/v1/appointments/{id}/no-show/resolve-rebook`, transitioning `appointment_services.task_execution_status` to `'RELEASED_NO_SHOW'` (excluded from `uq_active_appt_entitlement` while preserving historical `NO_SHOW` rows) and emitting `AppointmentNoShowReleasedEvent` so `automotive-operations` restores `service_entitlements` to `AVAILABLE` (`current_appointment_id = NULL`, no refund/fee/expiry). Any rebook attempt before `service_entitlements` reaches `AVAILABLE` is rejected (`409 ENTITLEMENT_NOT_AVAILABLE`).

### 3.4 Part 7 Race Conditions, Worked Scenarios & Part 8 Handoff (`P7-DEC-06`–`P7-DEC-08`)

- **12 Concurrency & Race Guarantees (`P7-DEC-07`)**: (1) Concurrent two-device scheduling $\to$ `service_entitlements` row lock (`AVAILABLE -> SCHEDULING`) + `uq_active_appt_entitlement`; (2) Duplicate `Idempotency-Key` + same payload $\to$ `uq_sched_attempt_idemp` replays `BOOKED`; (3) Same key + different payload $\to$ `canonical_request_hash` mismatch returns `409`; (4) Booking committed, ack lost $\to$ `operation_id` lookup reconciles `SCHEDULING -> SCHEDULED`; (5) Worker crashes after claim $\to$ `EntitlementSchedulingReconciliationJob` queries `operation_id` first; (6) Lease expires while original booking still running $\to$ `operation_id` + `fencing_generation` guard prevents double-booking; (7) Cancel overlaps reschedule $\to$ `service_appointments` `FOR UPDATE` + `expected_version` serializes winner; (8) Cancel overlaps check-in $\to$ `service_appointments` `FOR UPDATE` (`BOOKED -> CHECKED_IN` blocks subsequent pre-check-in cancel with `409`); (9) Completion event delivered twice $\to$ `consumer_inbox(consumer_name, event_id)` + `WHERE redeemed_at IS NULL`; (10) Refund races with completion $\to$ `service_entitlements` `FOR UPDATE` (`REDEEMED` blocks refund of performed service, `CANCELLED` blocks completion); (11) Reschedule redeemed entitlement $\to$ `status = 'REDEEMED'` rejected; (12) Two workers redeem same entitlement $\to$ `WHERE status IN ('SCHEDULED', 'IN_PROGRESS') AND redeemed_at IS NULL` (`affected_rows = 1`).
- **18 Worked Operational Scenarios**: Covers (1–2) material-free `SCHEDULE_LATER` purchase (`AVAILABLE`, no bay/stock hold) & booking 3 weeks later (`SCHEDULING -> SCHEDULED`, `BOOKED`), (3–4) refresh during uncertain attempt & two-device race, (5) multi-service single-visit booking (`Oil 30m + Inspection 30m + Brake 60m + buffer`), (6–7) atomic same-store reschedule & failed reschedule preserving original booking, (8–10) pre-check-in cancel restoring `AVAILABLE`, refund request via Part 6 `payment_refunds`, & `IN_SERVICE` cancel blocked (`409`), (11–12) `CHECKED_IN` with 1/3 tasks done (`IN_SERVICE`, not `COMPLETED`) & `NO_SHOW` (no auto-fee/redemption/refund), (13–14) store closure review flag & bay-outage same-time reassignment, and (15–18) post-lease callback reconciliation, crash recovery via `operation_id`, duplicate completion event dedupe, and double-redemption rejection.
- **Part 8 Handoff Contract (`P8-DEC-01`–`P8-DEC-08`)**: Part 8 creates `work_orders` (1 per visit) and `work_order_services` (`1:1` with `appointment_services.entitlement_id`, retiring `work_order_tasks` and material-consumption ledgers), executes manual manager assignment and employee `PENDING -> IN_PROGRESS -> COMPLETED`, redeems `service_entitlements` locally in `automotive-operations`, and emits `WorkOrderCompletedEvent` so `store-management` transitions `service_appointments` (`IN_SERVICE -> COMPLETED`) idempotently.

---

## 4. Target Consolidation Migration Plan (`appointment` :8097 → `store-management` :8098 — `P5-DEC-11`)

*(Documentation-only roadmap; **do not** delete `backend/services/appointment/` during Part 5.)*
1. **Database & Flyway**: Move `service_appointments`, `appointment_services`, and `appointment_reschedule_logs` into `store_management` Flyway migrations (`store_management_db`); retire `appointment_db`, `appointment_migrator`, and `appointment_app` roles.
2. **Endpoints & Clients**: Serve `/api/v1/stores/{storeId}/appointments/**` and `/api/v1/appointments/**` from `store-management` (:8098); update APISIX ingress routes and `automotive-operations` Spring HTTP client base URL from `appointment:8097` to `store-management:8098`.
3. **Events & Saga**: Update `AppointmentConfirmedEvent`, `AppointmentRescheduledEvent`, `AppointmentCancelledEvent` producer from `appointment` to `store-management` on `tirestore.events`. `automotive-operations` Saga calls `store-management` once for atomic bay+appointment hold/confirm.
4. **Kubernetes & Build**: Retire `appointment` Deployment/Service/Helm values and port `8097` in Phase 3; retain `7` independent Gradle projects.
