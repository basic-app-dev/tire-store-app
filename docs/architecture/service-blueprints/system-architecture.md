# System-Wide Architecture, Boundaries, and Capability Map

> **Status**: CANONICAL ARCHITECTURE BASELINE (Phase 2F-B-R)
> **Baseline Git HEAD**: `d6fa083cc00122b5ce32db9d16507fa54f09bca4`
> **System Boundaries**: 7 Target Standalone Spring Boot Microservices (`appointment` merged into `store-management` per `P5-DEC-01`, port 8097 retired), Next.js 14+ Web Portal, Expo Mobile App, Apache APISIX Gateway
> **Consolidated Domain Modules**: 17 Substantive Domain Modules (Store Administration, Bay Scheduling, Appointment Management consolidated in `store-management`)
> **Operational Activities**: Exactly 118 Cataloged Business Operations (`ACT-IDN-008`..`016` added per `P11-DEC-01`–`P11-DEC-10`)

---

## 1. System Context & Architectural Hierarchy

The Tire Store Platform operates across three primary domain groups comprising seven target standalone Spring Boot 4.2.x microservices (`P5-DEC-01`):

```
┌────────────────────────────────────────────────────────────────────────────────────────┐
│                        Automotive Platform Capability Hierarchy                        │
└────────────────────────────────────────────────────────────────────────────────────────┘
                                            │
    ┌───────────────────────────────────────┼───────────────────────────────────────┐
    ▼                                       ▼                                       ▼
Domain A: Automotive Services           Domain B: Used-Car Sales            Domain C: Shared Platform
  ├── automotive-operations (8091)        ├── vehicle-sales (8093)            ├── store-management (8098)
  │     ├── Cart & Checkout Module        │     ├── Sales Pipeline & Deal Mgt │     ├── Store Administration Module
  │     ├── Order & Fulfillment Module    │     └── Vehicle Sales Saga &      │     ├── Bay Scheduling Module
  │     └── Work Order & Workshop Module  │         Contracting Module        │     └── Appointment Management Module
  │                                       │                                   │         (merged from retired 8097)
  └── automotive-product (8092)           └── vehicle-product (8094)          ├── identity-access (8096)
        ├── Catalog & Services Module           ├── Vehicle Inventory &       │     ├── Identity & Access Mgt (IAM)
        ├── Vehicle Fitment Module              │   Condition Module          │     └── Customer Garage Module
        └── Branch Inventory & Stock            └── Vehicle Merchandising &   └── notification (8095) [PLANNED]
            Allocation Module                       Listing Module                  ├── Messaging & Multi-Channel
                                                                                    │   Delivery Module
                                                                                    └── Notification Governance &
                                                                                        Preferences Module
```

---

## 2. Standalone Microservice Portfolio & Port Allocations

| Service Name | Port | Primary Bounded Context | Approved Substantive Modules | Total Activities | Database / Storage Technology |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **`automotive-operations`** | 8091 | Active Carts, Checkout Sagas, Orders, Fulfillment & Work Orders | Cart & Checkout, Order & Commercial Fulfillment, Work Order & Workshop Execution | 22 | PostgreSQL (orders, sagas, work orders) + Redis (active carts) |
| **`automotive-product`** | 8092 | Catalog, Automotive Services, Fitment & Branch Inventory | Catalog & Services, Vehicle Fitment, Branch Inventory & Stock Allocation | 31 | PostgreSQL (catalog, specifications, branch inventory ledger) |
| **`vehicle-sales`** | 8093 | Used-Vehicle Sales Deals, Deposits & Sales Sagas | Sales Pipeline & Deal Management, Vehicle Sales Saga & Contracting | 7 | PostgreSQL (deals, sales contracts, trade-ins) |
| **`vehicle-product`** | 8094 | VIN-Specific Vehicle Inventory, Condition & Public Listings | Vehicle Inventory & Condition, Vehicle Merchandising & Listing | 10 | PostgreSQL (VIN vehicles, inspections, photo metadata) |
| **`notification`** | 8095 | Multi-Channel Message Delivery, Templates & Preferences | Messaging & Multi-Channel Delivery, Notification Governance & Preferences | 9 | PostgreSQL (templates, delivery logs) + RabbitMQ Consumer |
| **`identity-access`** | 8096 | Separated Customer & Employee Profiles, Provisioning & Lifecycle, Preferred Store, RBAC, Customer Garage | Identity & Access Management (IAM), Customer Garage | 16 | PostgreSQL (customers, employees, provisioning/lifecycle/switch attempts, role assignments, garage) |
| **`store-management`** | 8098 | Store Administration, GiST Bay Scheduling & Customer Appointments *(absorbs retired `appointment` :8097)* | Store Administration, Bay Scheduling, Appointment Management | 23 | PostgreSQL + PostGIS (stores, hours, closures, bays, GiST holds, appointments) |
| **TOTAL** | — | **7 Target Standalone Services** | **17 Substantive Modules** | **118** | **Strict single database ownership; zero cross-database queries** |

---

## 3. Strict Architectural Invariants

1. **Independent Build & Runtime**: Each of the 7 target services (`appointment` merged into `store-management` per `P5-DEC-01`) is an independent Gradle Kotlin DSL project (`backend/services/*`) with its own wrapper and dependencies. No shared root Gradle project or cross-service `project(":")` dependencies exist.
2. **Strict Entity Ownership & Zero Cross-Database SQL**: Each microservice owns its dedicated PostgreSQL database schema and Flyway migrations (`db/migration/V*.sql`). Direct cross-database joins, shared tables, foreign keys, or cross-service JPA entities are strictly forbidden. Inter-service interaction occurs exclusively via REST (OpenAPI) or RabbitMQ domain events.
3. **No Direct Client Database Access**: Next.js (`apps/customer-web`, `apps/employee-web`) and Expo (`apps/customer-mobile`, `apps/employee-mobile`) communicate exclusively via Apache APISIX Gateway (`http://api.tirestore.local:8090`) or backend REST endpoints, and never import internal source code from another frontend app.
4. **Apache APISIX Role Boundary (`SEC-04`, `P11-DEC-15`)**: APISIX acts strictly as a reverse proxy, TLS termination layer, edge JWT validator, spoofable-header stripper (`X-User-Id`, `X-Customer-Id`, `X-Employee-Id`, `X-Store-ID`, `X-Account-Type`), internal-route blocker (`/internal/**`, `validate-access`), and rate limiter. Downstream services independently validate JWTs and never trust APISIX or Kubernetes origin alone. **APISIX is never a Saga orchestrator.**
5. **Physical Inventory vs. Allocation Invariant**:
   - Reserving stock on checkout initiation increments `quantity_reserved`.
   - Payment authorization/capture transitions `quantity_reserved` $\to$ `quantity_allocated`. **`quantity_on_hand` remains unchanged!**
   - `quantity_on_hand` and `quantity_allocated` decrement **strictly upon physical fulfillment handover** (customer pickup PIN verification or work order installation completion via `ACT-PRD-031`).
6. **Mandatory Preferred Store Onboarding, Single-Store Cart & Account Separation (`P5-DEC-02`, `P11-DEC-01`–`05`, `P11-DEC-19`–`23`)**: Customer and employee accounts are strictly separated (`customers`, `employees`) using application-owned UUIDs mapped from `(identity_issuer, identity_subject)`. Web BFF sessions (`customer-web`, `employee-web`) use a dedicated, ACL-isolated frontend session Redis (`P11-DEC-22`), while `identity-access` owns application-editable customer profile fields (`ACT-IDN-017`, `P11-DEC-23`). Customers with `preferred_store_id IS NULL` or an `INACTIVE` preferred store must complete mandatory store-selection onboarding (dedicated onboarding layout in `customer-web`, dedicated route group outside `(tabs)` in `customer-mobile`, and backend `ACT-IDN-004` allowlist enforcement; no Skip, no silent nearest-store or default) before entering the normal customer application; every cart (`cart:account:{customer_id}`) and checkout is scoped to that `store_id`. Switching preferred stores is coordinated via durable `preferred_store_switch_attempts` (`RECONCILING_ABORT` guard), `ao-cart-coord:{customer_id}` / `cart_coordination_state`, `cart_switch_fences` (`fence_phase` + `cart_generation`), and `cart:switch-lock:{customer_id}` fencing.
7. **Service Package-by-Layer Code Convention**: Spring Boot services organize internal code under `com.tirestore.{service}.{module}.{layer}` (`controller`, `service`, `repository`, `model`, `dto`, `event`), preventing architectural erosion.
