# PayRoute — System Design Document (Phase 0)

> **Honesty & Scope Notice:** PayRoute is a portfolio-grade payment orchestration system built for educational and engineering evaluation. **All Payment Service Providers (PSPs) are simulated by a dedicated PSP simulator built as part of this repository; real PSPs and real payment networks are never called.** Every performance, routing, or resilience claim in this repository will come solely from reproducible, seeded experiments run on documented hardware.
>
> **Status:** This is the original target architecture and includes planned
> components and flows that are not implemented. For the shipped Phase 1–4
> MVP, current APIs, state transitions, and limitations, see the visitor
> [README](../README.md), the [technical README](./technical-readme.md), and
> [design decisions](./design-decisions.md).

---

## 1. Problem Statement & Core Invariant

When a merchant platform integrates with multiple Payment Service Providers (PSPs) to improve authorization rates and survive provider outages, it faces a fundamental distributed systems hazard: **the unknown outcome**.

If PayRoute sends an `AUTH` or `CAPTURE` request to `PSP-A` and the TCP read times out (or the connection drops after the request was transmitted), PayRoute cannot know whether:
1. `PSP-A` never received or rejected the request (customer was **not** charged), or
2. `PSP-A` processed the charge successfully, and only the HTTP response was lost (customer **was** charged).

Naively retrying on `PSP-B` risks **double-charging** the customer. Naively marking the payment `FAILED` loses a valid sale and causes accounting mismatch.

### The Core Invariant

> **INVARIANT:** For any `payment_intent`, **at most one successful capture ever exists** (`captured_attempt_id` and `payment_attempt` with `state = 'CAPTURED'`).

PayRoute guarantees this invariant across concurrent client retries, PSP timeouts, out-of-order/duplicate webhooks, application crashes, and multi-worker background processing through a combination of:
- A strict, centralized **Payment Intent State Machine** where `UNKNOWN` is never re-routed to another PSP until the original PSP confirms failure.
- **Idempotency keys** at both boundaries (Merchant -> PayRoute and PayRoute -> PSP).
- **Optimistic concurrency control** (`version` column) at the application layer backed by **PostgreSQL unique constraints, partial unique indexes, and deferred triggers** at the database layer.

---

## 2. Architecture: Modular Monolith

PayRoute is structured as a **modular monolith** with strict package boundaries under `com.payroute.*`, rather than microservices.

### 2.1 Why Modular Monolith (and Not Microservices)?

| Consideration | Modular Monolith (Chosen) | Microservices |
| :--- | :--- | :--- |
| **ACID Consistency** | State transition (`payment_intent`), audit log (`state_transition`), double-entry `ledger_entry`/`posting`, and `outbox_event` commit in **one PostgreSQL transaction**. | Requires distributed sagas or 2PC across services, introducing partial-failure states inside the orchestrator itself. |
| **Operational Overhead** | Single JVM deployment + single Postgres instance + FastAPI simulator. Easy to run, debug, and test deterministically with Testcontainers. | Requires service discovery, distributed tracing, contract tests, and per-service DBs with zero business benefit at this scale. |
| **Latency** | In-process Java method calls (`< 1 ms`) between `intent`, `routing`, and `ledger`. | Network hops + JSON/Protobuf serialization between internal components. |
| **Future Extraction** | Strict module boundaries + `outbox_event` allow extracting `psp` adapters or `resolver` into standalone processes later if scaling demands diverge. | Premature boundary lock-in before domain boundaries stabilize. |

### 2.2 Module Boundaries & Dependency Rules

All domain logic lives in 10 top-level packages with a strict acyclic dependency structure (to be enforced via ArchUnit / visibility rules in Phase 1):

```text
com.payroute
 ├── api         # REST controllers, DTOs, ProblemDetail exception handler, OpenAPI, Security filters
 ├── admin       # Admin endpoints (PSP health view, routing rule updates, manual review queue)
 ├── intent      # PaymentIntent & PaymentAttempt lifecycle, state machine, idempotency service
 ├── routing     # Rule engine (Phase 1), health window tracking, Bandit/EWMA selector (Phase 8)
 ├── psp         # PspAdapter SPI, Resilience4j wrappers, concrete HTTP clients for simulated PSPs
 ├── webhook     # Signature verification, (psp, event_id) dedupe, monotonic state application
 ├── ledger      # Double-entry accounting service (JdbcTemplate), account definitions
 ├── outbox      # Transactional outbox writer & background at-least-once publisher
 ├── resolver    # Background worker polling UNKNOWN intents/refunds via SKIP LOCKED
 └── common      # Shared value types (Money/currency, Clock, RequestHasher, Problem exceptions)
```

**Dependency Direction:**
- `api` -> `intent`, `admin`, `webhook`, `common`
- `intent` -> `routing`, `psp` (interface), `ledger`, `outbox`, `common`
- `webhook` -> `intent`, `ledger`, `outbox`, `common`
- `resolver` -> `intent`, `psp` (interface), `ledger`, `outbox`, `common`
- `routing`, `ledger`, `outbox`, `psp` -> `common` (no circular dependencies back to `intent` or `api`)

```mermaid
flowchart TB
    Merchant["Merchant Platform"] -->|REST + Idempotency-Key + API Key| API["api (Spring MVC + Security)"]
    Ops["OPS / FINANCE / ADMIN"] -->|REST + JWT| API
    PSPSim["PSP Simulator (FastAPI)"] -->|Signed Webhooks| Webhook["webhook"]

    subgraph PayRoute["PayRoute Modular Monolith (Spring Boot 3 / Java 21)"]
        API --> Intent["intent (State Machine + Idempotency)"]
        API --> Admin["admin"]
        Webhook --> Intent
        Intent --> Routing["routing (Rules / Bandit)"]
        Intent --> PSP["psp (Adapters + Resilience4j)"]
        Intent --> Ledger["ledger (Double-Entry)"]
        Intent --> Outbox["outbox (Transactional Events)"]
        Resolver["resolver (SKIP LOCKED Worker)"] --> Intent
        Resolver --> PSP
        OutboxPub["Outbox Publisher"] --> Outbox
    end

    PSP -->|HTTP + PSP Idempotency Key| PSPSim
    PayRoute --> PG[("PostgreSQL 16 (Flyway, Triggers, Partial Indexes)")]
    OutboxPub -->|At-least-once HTTP| Merchant
```

### 2.3 Tech Stack & Per-Module Persistence Strategy

Both **Spring Data JPA** and **JdbcTemplate** are used intentionally—never arbitrarily—sharing the same `JpaTransactionManager` / DataSource:

| Module | Data Access Choice | Justification |
| :--- | :--- | :--- |
| `intent`, `admin`, `webhook`, `outbox` | **Spring Data JPA** | Clean aggregate mapping (`PaymentIntent`, `Refund`, `RoutingRule`), declarative `@Version` optimistic locking, and concise CRUD without boilerplate. |
| `ledger` | **JdbcTemplate** | Ledger entries and postings are append-only, bulk-inserted in pairs/batches, and never updated. Bypassing Hibernate dirty-checking and entity caching makes double-entry inserts explicit, fast, and immune to accidental ORM mutations. |
| `resolver` | **JdbcTemplate** | Needs explicit PostgreSQL locking syntax (`SELECT ... FOR UPDATE SKIP LOCKED LIMIT ?`) and concise update queries without loading full Hibernate object graphs. |
| `routing` (health windows) | **JdbcTemplate** | Time-bucketed `INSERT ... ON CONFLICT DO UPDATE` upserts for `psp_health_window` are cleaner and safer in native SQL than JPA. |
| `common` / `idempotency_record` | **JdbcTemplate** | Needs `INSERT ... ON CONFLICT DO NOTHING` / atomic check-and-insert semantics directly against unique constraints. |

> **Critical JPA + JdbcTemplate Mixing Rule:** When a single `@Transactional` method uses JPA (`EntityManager`) and `JdbcTemplate` together (for example, `intent` updating `payment_intent` via JPA and calling `ledger` to insert postings via `JdbcTemplate`), Hibernate must flush pending entity changes *before* `JdbcTemplate` queries or inserts rows that reference those entities via foreign keys (or vice versa, if `JdbcTemplate` updates a table JPA later reads). In PayRoute, `intent` always persists/flushes the intent state change before invoking `ledger` in the same transaction, and `JdbcTemplate` never mutates JPA-managed tables in the same unit of work.

### 2.4 Critical Transaction Boundary Rule: Never Hold DB Connections Across Network I/O

A common payment-system outage occurs when an engineer wraps an entire `confirm` call (`load intent -> call PSP HTTP -> save result`) in one `@Transactional` method. If a PSP stalls for 10 seconds under load, every concurrent request holds a HikariCP database connection idle while waiting on HTTP, exhausting the DB pool and taking down unrelated endpoints (like `GET` and health checks).

PayRoute strictly splits every external PSP interaction into **three phases**:
1. **TX1 (Short DB Transaction):** Validate state, reserve `ROUTED -> AUTH_PENDING` (or `CAPTURE_PENDING`), create `payment_attempt` with a newly generated deterministic `psp_idempotency_key`, increment `version`, and **commit**. DB connection is immediately released.
2. **External Call (No DB Transaction):** Call the PSP adapter over HTTP with Resilience4j timeout/circuit breaker.
3. **TX2 (Short DB Transaction):** Reload `payment_intent` (checking `version`), verify no webhook already resolved the attempt concurrently, apply outcome (`AUTHORISED`, `CAPTURED`, `FAILED`, or `UNKNOWN`), write `state_transition`, `ledger_entry`/`posting` (if captured), and `outbox_event`, and **commit**.

If the process crashes between TX1 and TX2, the `payment_intent` remains in `AUTH_PENDING` / `CAPTURE_PENDING`. A stuck-pending sweep (or the resolver once aged past the call timeout) moves stale `*_PENDING` attempts to `UNKNOWN` and queries the original PSP using the persisted `psp_idempotency_key`.

---

## 3. Payment Intent & Refund State Machines

### 3.1 Payment Intent States

1. `CREATED` — Intent created and validated; no PSP selected yet.
2. `ROUTED` — PSP selected for an attempt; ready to execute `AUTH`.
3. `AUTH_PENDING` — `AUTH` request persisted and in-flight to a PSP.
4. `AUTHORISED` — PSP confirmed funds are held/authorized; ready for capture.
5. `CAPTURE_PENDING` — `CAPTURE` request persisted and in-flight to the *same* PSP that authorized it.
6. `CAPTURED` — **Terminal success.** Funds captured; double-entry ledger posted.
7. `FAILED` — Definitive failure confirmed by PSP (or pre-auth validation). Can only re-enter `ROUTED` via explicit re-routing if the failure occurred during `AUTH` (never after an `UNKNOWN` capture).
8. `CANCELLED` — **Terminal cancellation** (explicitly cancelled from `CREATED`, `ROUTED`, or `AUTHORISED` via void).
9. `UNKNOWN` — Timeout, connection reset, or ambiguous 5xx from PSP during `AUTH` or `CAPTURE`. **Never re-routed to another PSP.**
10. `MANUAL_REVIEW` — **Terminal automated state** (requires OPS resolution) when `UNKNOWN` remains unresolved past the configurable resolver window.

### 3.2 Centralized Transition Table

All state changes pass through a single `PaymentStateMachine` component backed by an immutable transition table (`Map<PaymentState, Set<PaymentState>>`). Any transition not in this table throws `IllegalStateTransitionException` and logs a structured warning.

| From State | Allowed To States | Trigger / Actor | Domain Guard |
| :--- | :--- | :--- | :--- |
| `CREATED` | `ROUTED` | Confirm orchestrator | Routing rule / bandit returns candidate PSP |
| `CREATED` | `CANCELLED` | Merchant `cancel` | No active attempt |
| `ROUTED` | `AUTH_PENDING` | Confirm orchestrator (TX1) | New `payment_attempt(operation=AUTH)` created |
| `ROUTED` | `CANCELLED` | Merchant `cancel` | Before `AUTH_PENDING` |
| `AUTH_PENDING` | `AUTHORISED` | PSP `AUTH` response / Webhook | Matching attempt `operation=AUTH` |
| `AUTH_PENDING` | `CAPTURED` | PSP auto-capture response / Webhook | Only if PSP flow supports combined auth+capture; sets `captured_attempt_id` |
| `AUTH_PENDING` | `FAILED` | PSP definitive decline/error / Webhook | PSP explicitly confirmed failure |
| `AUTH_PENDING` | `UNKNOWN` | Timeout / 5xx / network error / Crash sweep | Attempt marked `UNKNOWN`, `operation=AUTH` |
| `AUTHORISED` | `CAPTURE_PENDING` | Capture orchestrator (TX1) | Must target the **same PSP** as the `AUTHORISED` attempt |
| `AUTHORISED` | `CANCELLED` | Void / Merchant `cancel` | Void confirmed by original PSP |
| `CAPTURE_PENDING` | `CAPTURED` | PSP `CAPTURE` response / Webhook | Sets `captured_attempt_id` + posts ledger |
| `CAPTURE_PENDING` | `FAILED` | PSP definitive capture failure | Capture failed definitively |
| `CAPTURE_PENDING` | `UNKNOWN` | Timeout / 5xx / network error / Crash sweep | Attempt marked `UNKNOWN`, `operation=CAPTURE` |
| `UNKNOWN` | `AUTHORISED` | Resolver / Late Webhook | Original attempt had `operation=AUTH` and PSP confirmed `AUTHORISED` |
| `UNKNOWN` | `CAPTURED` | Resolver / Late Webhook | Original PSP confirmed `CAPTURED` -> sets `captured_attempt_id` + posts ledger |
| `UNKNOWN` | `FAILED` | Resolver / Late Webhook | Original PSP explicitly confirmed `FAILED` |
| `UNKNOWN` | `MANUAL_REVIEW` | Resolver | Resolution deadline (`resolver.max-window`) elapsed with PSP still unavailable |
| `FAILED` | `ROUTED` | Failover / Merchant retry confirm | **Only if** no attempt is `UNKNOWN` or `CAPTURED`, and last failure was a retryable `AUTH` failure (never after `CAPTURE` failure) |
| `MANUAL_REVIEW` | `CAPTURED`, `FAILED`, `AUTHORISED` | Admin/OPS manual resolution (Phase 6+) | Explicit OPS actor with audit reason (and ledger posting if `CAPTURED`) |
| `CAPTURED`, `CANCELLED` | *(none)* | — | Strictly terminal; no outbound transitions |

> **Why `CAPTURE` failure does not re-route to another PSP:** An authorization (`AUTH`) locks funds at the customer's issuing bank through `PSP-A` under `PSP-A`'s `psp_ref`. `PSP-B` has no knowledge of that authorization and cannot capture it. Therefore, only `AUTH` failures (once confirmed by the original PSP) may be re-routed to `PSP-B`.

### 3.3 Monotonic Webhook State-Rank Rule

Webhooks can arrive duplicated or out of order (e.g., `AUTH_PENDING` arriving after `AUTHORISED` or `CAPTURED`). To guarantee state never moves backward:

1. Every webhook carries a `psp_ref` (or `psp_idempotency_key`) binding it to a specific `payment_attempt`. Webhooks for an outdated/superseded attempt cannot regress the intent.
2. Each state has a monotonic rank for webhook progression:
   - `CREATED (10)` < `ROUTED (20)` < `AUTH_PENDING (30)` < `AUTHORISED (40)` < `CAPTURE_PENDING (50)` < `FAILED (80)` / `CAPTURED (100)` / `CANCELLED (100)` / `MANUAL_REVIEW (100)`.
   - `UNKNOWN (35 or 55 depending on operation)` can advance forward to `AUTHORISED (40)`, `FAILED (80)`, or `CAPTURED (100)`, **never** backward to `AUTH_PENDING (30)` or `CAPTURE_PENDING (50)`.
3. If `rank(incoming_state) <= rank(current_state)` (or transition is not in the transition table), the webhook is recorded in `psp_webhook_event` as `processed_at = NOW()` and **ignored safely as a no-op** (HTTP 200 returned to PSP).

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> ROUTED : Select PSP
    CREATED --> CANCELLED : Cancel

    ROUTED --> AUTH_PENDING : Start AUTH Attempt
    ROUTED --> CANCELLED : Cancel

    AUTH_PENDING --> AUTHORISED : PSP Auth OK
    AUTH_PENDING --> FAILED : PSP Auth Declined/Err
    AUTH_PENDING --> UNKNOWN : Timeout / Net Err

    FAILED --> ROUTED : Re-route (Retryable AUTH only)

    AUTHORISED --> CAPTURE_PENDING : Start CAPTURE (Same PSP)
    AUTHORISED --> CANCELLED : Void

    CAPTURE_PENDING --> CAPTURED : PSP Capture OK (+ Ledger)
    CAPTURE_PENDING --> FAILED : PSP Capture Err
    CAPTURE_PENDING --> UNKNOWN : Timeout / Net Err

    UNKNOWN --> AUTHORISED : Resolver/Webhook (AUTH OK)
    UNKNOWN --> CAPTURED : Resolver/Webhook (CAPTURED + Ledger)
    UNKNOWN --> FAILED : Resolver/Webhook (PSP Confirmed Fail)
    UNKNOWN --> MANUAL_REVIEW : Resolver Window Expired

    CAPTURED --> [*]
    CANCELLED --> [*]
```

### 3.4 Refund Entity State Machine

Refunds are modeled as a separate `refund` entity linked to a `CAPTURED` `payment_intent` so multiple partial refunds can happen independently without complicating the payment intent states.

- **States:** `REFUND_PENDING`, `REFUNDED`, `REFUND_FAILED`, `REFUND_UNKNOWN`.
- **Transitions:**
  - `REFUND_PENDING -> REFUNDED` (PSP confirms refund; posts reversing double-entry ledger entry; commits `outbox_event`).
  - `REFUND_PENDING -> REFUND_FAILED` (PSP confirms failure; releases reserved `refunded_amount_minor` if reserved upfront, or keeps committed refunded amount untouched — see below).
  - `REFUND_PENDING -> REFUND_UNKNOWN` (timeout/ambiguity -> picked up by resolver against original PSP).
  - `REFUND_UNKNOWN -> REFUNDED | REFUND_FAILED` (via resolver/webhook).
- **Partial Refund Concurrency Invariant:**
  To prevent two concurrent partial refund requests of `600` each on a `1000` capture from both passing validation, `POST /refunds` executes inside TX1:
  1. Lock the `payment_intent` row (optimistic `version` or `SELECT ... FOR UPDATE` on that single intent row) and compute `reserved = SUM(amount_minor)` of `refund` rows where `intent_id = ? AND state IN ('REFUND_PENDING', 'REFUND_UNKNOWN', 'REFUNDED')`.
  2. Reject with HTTP 409/422 if `reserved + new_amount > intent.amount_minor`.
  3. On `REFUNDED`, update `payment_intent.refunded_amount_minor += refund.amount_minor` (enforced by PostgreSQL `CHECK (refunded_amount_minor >= 0 AND refunded_amount_minor <= amount_minor)`).

---

## 4. PostgreSQL Data Model & Database Guarantees

All monetary amounts use `BIGINT` minor units (e.g., paise for INR, cents for USD). Floating-point types (`FLOAT`, `DOUBLE`, `REAL`) are forbidden.

### 4.1 Schema Definition

| Table | Key Columns & Types | Constraints & Indexes |
| :--- | :--- | :--- |
| `merchant` | `id UUID PK`, `name TEXT NOT NULL`, `api_key_hash TEXT NOT NULL UNIQUE`, `status TEXT NOT NULL`, `created_at TIMESTAMPTZ NOT NULL` | `CHECK (status IN ('ACTIVE', 'SUSPENDED'))` |
| `payment_intent` | `id UUID PK`, `merchant_id UUID FK`, `idempotency_key TEXT NOT NULL`, `request_hash TEXT NOT NULL`, `amount_minor BIGINT NOT NULL`, `currency CHAR(3) NOT NULL`, `payment_method TEXT NOT NULL`, `bank_code TEXT`, `state TEXT NOT NULL`, `version BIGINT NOT NULL DEFAULT 0`, `captured_attempt_id UUID NULL FK`, `refunded_amount_minor BIGINT NOT NULL DEFAULT 0`, `created_at TIMESTAMPTZ NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | `UNIQUE (merchant_id, idempotency_key)`<br>`CHECK (amount_minor > 0)`<br>`CHECK (refunded_amount_minor >= 0 AND refunded_amount_minor <= amount_minor)`<br>`INDEX idx_intent_state_updated (state, updated_at)` |
| `payment_attempt` | `id UUID PK`, `intent_id UUID FK`, `psp TEXT NOT NULL`, `psp_idempotency_key TEXT NOT NULL`, `psp_ref TEXT`, `operation TEXT NOT NULL`, `state TEXT NOT NULL`, `request_hash TEXT NOT NULL`, `started_at TIMESTAMPTZ NOT NULL`, `finished_at TIMESTAMPTZ`, `outcome TEXT`, `error_code TEXT` | `UNIQUE (psp_idempotency_key)`<br>`CHECK (operation IN ('AUTH', 'CAPTURE'))`<br>**Partial Unique Index:** `UNIQUE (intent_id) WHERE state = 'CAPTURED'`<br>`INDEX idx_attempt_psp_ref (psp, psp_ref)` |
| `state_transition` | `id UUID PK`, `intent_id UUID FK`, `from_state TEXT`, `to_state TEXT NOT NULL`, `cause TEXT NOT NULL`, `actor TEXT NOT NULL`, `at TIMESTAMPTZ NOT NULL` | Append-only trigger (block `UPDATE`/`DELETE`)<br>`INDEX idx_transition_intent_at (intent_id, at)` |
| `refund` | `id UUID PK`, `intent_id UUID FK`, `amount_minor BIGINT NOT NULL`, `state TEXT NOT NULL`, `idempotency_key TEXT NOT NULL`, `psp_idempotency_key TEXT NOT NULL UNIQUE`, `psp_ref TEXT`, `created_at TIMESTAMPTZ NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | `UNIQUE (intent_id, idempotency_key)`<br>`CHECK (amount_minor > 0)` |
| `psp_webhook_event` | `id UUID PK`, `psp TEXT NOT NULL`, `event_id TEXT NOT NULL`, `payload JSONB NOT NULL`, `signature_valid BOOLEAN NOT NULL`, `received_at TIMESTAMPTZ NOT NULL`, `processed_at TIMESTAMPTZ` | `UNIQUE (psp, event_id)` |
| `routing_rule` | `id UUID PK`, `priority INT NOT NULL`, `match JSONB NOT NULL`, `psp_order TEXT[] NOT NULL`, `active BOOLEAN NOT NULL DEFAULT TRUE`, `updated_at TIMESTAMPTZ NOT NULL` | `INDEX idx_routing_active_prio (active, priority)` |
| `psp_health_window` | `psp TEXT NOT NULL`, `method TEXT NOT NULL`, `bank TEXT NOT NULL DEFAULT ''`, `bucket_start TIMESTAMPTZ NOT NULL`, `attempts INT NOT NULL`, `successes INT NOT NULL`, `timeouts INT NOT NULL`, `p95_latency_ms INT NOT NULL` | `PRIMARY KEY (psp, method, bank, bucket_start)` |
| `idempotency_record` | `merchant_id UUID NOT NULL`, `key TEXT NOT NULL`, `endpoint TEXT NOT NULL`, `request_hash TEXT NOT NULL`, `response_status INT NOT NULL`, `response_body JSONB NOT NULL`, `created_at TIMESTAMPTZ NOT NULL` | `PRIMARY KEY (merchant_id, endpoint, key)` |
| `outbox_event` | `id UUID PK`, `aggregate_id UUID NOT NULL`, `type TEXT NOT NULL`, `payload JSONB NOT NULL`, `attempts INT NOT NULL DEFAULT 0`, `next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`, `created_at TIMESTAMPTZ NOT NULL`, `published_at TIMESTAMPTZ NULL` | `INDEX idx_outbox_unpublished (next_attempt_at) WHERE published_at IS NULL` |
| `account` | `id UUID PK`, `code TEXT NOT NULL UNIQUE`, `type TEXT NOT NULL` | `CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE'))` |
| `ledger_entry` | `id UUID PK`, `idempotency_key TEXT NOT NULL UNIQUE`, `intent_id UUID FK`, `effective_at TIMESTAMPTZ NOT NULL` | Append-only trigger (block `UPDATE`/`DELETE`) |
| `posting` | `id UUID PK`, `entry_id UUID FK`, `account_id UUID FK`, `debit_minor BIGINT NOT NULL`, `credit_minor BIGINT NOT NULL` | `CHECK (debit_minor >= 0 AND credit_minor >= 0 AND (debit_minor > 0) <> (credit_minor > 0))`<br>Append-only trigger + Deferred balance constraint trigger |

```mermaid
erDiagram
    MERCHANT ||--o{ PAYMENT_INTENT : owns
    PAYMENT_INTENT ||--o{ PAYMENT_ATTEMPT : has
    PAYMENT_INTENT ||--o{ STATE_TRANSITION : logs
    PAYMENT_INTENT ||--o{ REFUND : has
    PAYMENT_INTENT ||--o{ LEDGER_ENTRY : settles
    LEDGER_ENTRY ||--|{ POSTING : contains
    ACCOUNT ||--o{ POSTING : classifies
    PAYMENT_INTENT ||--o{ OUTBOX_EVENT : emits
```

### 4.2 Database-Enforced Invariants (Triggers & Indexes)

Application-level checks can have race conditions or bugs. PostgreSQL acts as the final line of defense:

1. **At Most One Capture Per Intent (Partial Unique Index):**
   ```sql
   CREATE UNIQUE INDEX uq_one_captured_attempt_per_intent
       ON payment_attempt (intent_id)
       WHERE state = 'CAPTURED';
   ```
   Even if two threads or workers simultaneously receive success from two attempts or duplicate calls, PostgreSQL rejects the second `CAPTURED` row with `23505 unique_violation`.

2. **Double-Entry Balance Enforced at Commit (Deferred Constraint Trigger):**
   Because individual `posting` rows are inserted sequentially inside a transaction, a normal row-level `CHECK` cannot verify that a 2-row entry balances. We use a PostgreSQL `DEFERRABLE INITIALLY DEFERRED` constraint trigger on `posting`:
   ```sql
   CREATE CONSTRAINT TRIGGER trg_check_ledger_entry_balanced
       AFTER INSERT OR UPDATE OR DELETE ON posting
       DEFERRABLE INITIALLY DEFERRED
       FOR EACH ROW
       EXECUTE FUNCTION fn_assert_ledger_entry_balanced();
   ```
   At `COMMIT`, `fn_assert_ledger_entry_balanced()` verifies `SUM(debit_minor) = SUM(credit_minor)` and `COUNT(*) >= 2` for `entry_id`, aborting the entire transaction (including the `CAPTURED` state change!) if unbalanced.

3. **Append-Only Ledger & Audit History:**
   `BEFORE UPDATE OR DELETE` triggers on `ledger_entry`, `posting`, and `state_transition` unconditionally `RAISE EXCEPTION 'Table % is append-only', TG_TABLE_NAME`. Corrections in accounting are always new offsetting entries, never mutations.

4. **Chart of Accounts (Minimal & Clear):**
   - `PSP_RECEIVABLE:<psp>` (`ASSET`) — Money owed to PayRoute/merchant by the PSP upon capture.
   - `MERCHANT_PAYABLE:<merchant_id>` or `MERCHANT_CLEARING` (`LIABILITY`) — Money owed to the merchant.
   - On **Capture** of `10000`: `DEBIT PSP_RECEIVABLE 10000`, `CREDIT MERCHANT_CLEARING 10000`.
   - On **Refund** of `4000`: `DEBIT MERCHANT_CLEARING 4000`, `CREDIT PSP_RECEIVABLE 4000`.

---

## 5. Core Logic & Resilience Design

### 5.1 Idempotency Engine
- `POST /v1/payment-intents` and `POST /v1/payment-intents/{id}/refunds` require the `Idempotency-Key` header.
- Request body is canonicalized (deterministic key ordering) and hashed with SHA-256 (`request_hash`).
- Lookup/insert on `(merchant_id, endpoint, idempotency_key)`:
  - Not found -> process request, store `(response_status, response_body, request_hash)` inside the same DB transaction as the entity creation (or via `idempotency_record` unique constraint).
  - Found with **same `request_hash`** -> return stored `response_status` and `response_body` immediately without re-executing business logic.
  - Found with **different `request_hash`** -> return `422 Unprocessable Entity` (`application/problem+json`) with error code `IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`.
- `POST /v1/payment-intents/{id}/confirm` and `/capture`: inherently idempotent per state (e.g., confirming an already `AUTHORISED` or `CAPTURED` intent returns `200 OK` with current state; if `AUTH_PENDING` / `CAPTURE_PENDING` / `UNKNOWN`, returns `202 Accepted` / `200 OK` with current state without spawning a duplicate PSP call).

### 5.2 PSP Idempotency & Resilience4j Policy
- Every `payment_attempt` generates a unique `psp_idempotency_key` (UUID) persisted in **TX1 before any HTTP call**.
- **Timeouts:** PayRoute's HTTP/Resilience4j `TimeLimiter` timeout per PSP call (e.g., `2000 ms`) is strictly shorter than the inbound caller timeout / server request timeout (e.g., `10000 ms` total budget across failover) so the orchestrator can transition cleanly rather than letting the client hang or disconnect mid-flight.
- **Retries:** Resilience4j `Retry` (exponential backoff + randomized jitter, e.g., `100 ms`, `200 ms`) is enabled **only** for calls carrying `psp_idempotency_key` on safe transport errors (`ConnectException`, transient 502/503 *before* timeout budget expires) and **only** on `GET /status` enquiries. A `ReadTimeout` during `AUTH`/`CAPTURE` after the request left the socket is treated as `UNKNOWN` immediately rather than risking multiple failover attempts.
- **Circuit Breaker:** One Resilience4j `CircuitBreaker` instance **per PSP** (`psp-a`, `psp-b`). Counts HTTP 5xx and timeouts as failures; **excludes business card declines** (e.g. `402 INSUFFICIENT_FUNDS`, `400 INVALID_CARD`) via `ignoreExceptions` so legitimate customer declines do not trip a healthy PSP's circuit breaker!

### 5.3 Unknown-Outcome Resolver
- Runs on a configurable scheduled interval (e.g. every `5s` in dev, `1s` in chaos tests).
- Claims a batch of intents in `UNKNOWN` (and stale `AUTH_PENDING`/`CAPTURE_PENDING` older than `call_timeout * 2`, and `REFUND_UNKNOWN`) using PostgreSQL:
  ```sql
  SELECT id FROM payment_intent
  WHERE state = 'UNKNOWN' AND next_resolve_at <= NOW()
  ORDER BY next_resolve_at ASC
  LIMIT 20
  FOR UPDATE SKIP LOCKED;
  ```
- Why `SKIP LOCKED`? Multiple application instances (or multiple worker threads) never contend on the same row and never query the PSP twice for the same intent concurrently.
- Queries the **original** PSP's status endpoint (`GET /psp/{psp}/payments/{psp_idempotency_key}`) outside a long transaction.
- **Backoff & Escalation:** Exponential backoff (`5s, 15s, 45s, ...`). If `now - unknown_since > resolver.max-window` (configurable, e.g. `5 minutes`), transitions intent to `MANUAL_REVIEW` and emits an `outbox_event`.

### 5.4 Transactional Outbox
- Any state change that merchants care about (`CAPTURED`, `FAILED`, `AUTHORISED`, `MANUAL_REVIEW`, `REFUNDED`, `REFUND_FAILED`) inserts a row into `outbox_event` inside **the exact same transaction** as the `payment_intent` / `refund` update.
- A background publisher polls `outbox_event WHERE published_at IS NULL AND next_attempt_at <= NOW()` with `FOR UPDATE SKIP LOCKED`, delivers webhook notifications to the merchant (or logs/stores in local test sink), and sets `published_at = NOW()`.
- Delivery is **at-least-once**; consumers deduplicate using `outbox_event.id`.

### 5.5 Routing Strategy (Phased Evolution)
- **Phase 1–4:** Ordered `routing_rule` rows (`priority ASC`) matching `JSONB` criteria (`method`, `currency`, `amount_min`/`amount_max`, `bank`), returning an ordered `psp_order` list (e.g., `["psp-a", "psp-b"]`).
- **Phase 5:** Skips PSPs whose Resilience4j circuit breaker is `OPEN`, failing over synchronously **only** on confirmed non-card-decline PSP failure (never on `UNKNOWN`).
- **Phase 8 (Intelligence Extension):** Beta-Thompson sampling per `(psp, method, bank)` combined with EWMA/CUSUM change detection on `psp_health_window` to detect soft degradation before the circuit breaker trips. Strictly advisory: the routing module **only returns an ordered PSP list** and never touches payment state or the ledger.

---

## 6. API Contract & Security Model

### 6.1 Endpoints & RBAC Matrix

| Method & Path | Purpose | Headers / Params | Allowed Roles |
| :--- | :--- | :--- | :--- |
| `POST /v1/payment-intents` | Create payment intent | `Idempotency-Key` (required) | `MERCHANT` |
| `POST /v1/payment-intents/{id}/confirm` | Route & authorize (or auto-capture if requested) | — | `MERCHANT` |
| `POST /v1/payment-intents/{id}/capture` | Capture an `AUTHORISED` intent | — | `MERCHANT` |
| `GET /v1/payment-intents/{id}` | Fetch current state + full `state_transition` history | — | `MERCHANT` (own only), `OPS`, `FINANCE`, `ADMIN` |
| `POST /v1/payment-intents/{id}/refunds` | Create partial or full refund | `Idempotency-Key` (required) | `MERCHANT` |
| `POST /v1/webhooks/{psp}` | Receive async PSP event | `X-PSP-Signature`, `X-PSP-Timestamp` | Public (HMAC-SHA256 verified) |
| `GET /v1/admin/psp-health?window=` | View windowed PSP health metrics | `window` (e.g. `5m`, `1h`) | `OPS`, `FINANCE`, `ADMIN` |
| `PUT /v1/admin/routing-rules` | Replace/update ordered routing rules | — | `ADMIN` |
| `GET /v1/admin/manual-review` | List intents in `MANUAL_REVIEW` | pagination | `OPS`, `FINANCE`, `ADMIN` |

- **Tenant Isolation:** `MERCHANT` requests are authenticated via `X-API-Key` -> SHA-256 hash lookup in `merchant`. Every merchant query filters by `merchant_id = principal.merchantId`; accessing another merchant's intent returns `404 Not Found` (preventing ID enumeration / IDOR).
- **Internal Roles:** `OPS`, `FINANCE` (strictly read-only across `GET` endpoints), and `ADMIN` authenticate via stateless Spring Security JWT (`Authorization: Bearer <token>`).
- **Uniform Error Format:** All 4xx/5xx responses conform to RFC 9457 `application/problem+json` (`type`, `title`, `status`, `detail`, `instance`, plus `errorCode` and `traceId`).

---

## 7. PSP Simulator Design (FastAPI)

Built as a standalone **Python 3.11 + FastAPI** service (`psp-simulator/`) running alongside PayRoute in Docker Compose.

### Why Python FastAPI?
1. **True network boundary:** Exercises real HTTP timeouts, connection resets, and socket behavior against PayRoute's HTTP client and Resilience4j stack (unlike in-JVM mocks).
2. **Async latency injection:** `asyncio.sleep` models tail-latency distributions (log-normal / bimodal) across hundreds of concurrent requests with minimal memory.
3. **Deterministic seeded fault profiles:** Configured via a `/control/scenario` endpoint or startup config with an explicit `seed` so every chaos and routing benchmark is 100% reproducible.

### Supported Fault Modes
- **Latency distributions:** Normal / log-normal / spike profiles per PSP.
- **Random failures:** Configurable probability of `503 PSP_UNAVAILABLE` vs `402 CARD_DECLINED`.
- **Timeout-after-success:** Sleeps past PayRoute's read timeout *after* committing the charge inside the simulator's in-memory store (triggering the exact `UNKNOWN` scenario).
- **Idempotency enforcement:** Respects `Idempotency-Key` in simulator store so status queries and safe retries return the original outcome accurately.
- **Webhook anomalies:** Configurable duplicate delivery, out-of-order delivery (e.g., `CAPTURED` before `AUTHORISED`), and invalid-signature test mode.
- **Scheduled outages:** Time-windowed outage schedules (e.g., `PSP-A` drops to 20% success between `t=30s` and `t=90s`) for Phase 7 & Phase 8 routing evaluations.
- **Unreliable status endpoint:** Configurable failure rate on `GET /payments/{idempotencyKey}/status` to test `MANUAL_REVIEW` escalation.

---

## 8. Risks, Mitigations & Known Limitations

### 8.1 Technical Risks & Mitigations

| Risk | Impact | Mitigation |
| :--- | :--- | :--- |
| **DB pool exhaustion during PSP latency spikes** | Entire API becomes unresponsive | Strict TX1 -> HTTP -> TX2 split; no DB connection held during PSP HTTP calls. |
| **Double capture from concurrent confirm + webhook** | Violates core invariant | Optimistic lock (`version`) + partial unique index `uq_one_captured_attempt_per_intent` + ledger idempotency key. |
| **Application crash between PSP response and TX2 commit** | Intent stuck in `AUTH_PENDING` / `CAPTURE_PENDING` | Periodic sweep moves aged `*_PENDING` intents to `UNKNOWN`; resolver queries original PSP with persisted `psp_idempotency_key`. |
| **Unbalanced or mutated ledger data** | Silent financial corruption | Deferred PostgreSQL `CONSTRAINT TRIGGER` checks `debits == credits` at commit; triggers block `UPDATE`/`DELETE`. |
| **JPA cache stale reads after JdbcTemplate writes** | Lost updates or FK failures | Clear module separation; JPA flushes before `JdbcTemplate` ledger/outbox writes in the same transaction. |
| **Merchant retries with altered amount using same `Idempotency-Key`** | Silent wrong charge | Canonical SHA-256 `request_hash` check returns HTTP `422` on mismatch. |
| **Unbounded `UNKNOWN` polling hammering degraded PSP** | Cascading failure | Per-PSP circuit breaker + exponential backoff + finite `resolver.max-window` -> `MANUAL_REVIEW`. |

### 8.2 Explicit Limitations (Honest Scope Boundaries)
1. **Simulated PSPs only:** No real card schemes, UPI rails, 3DS challenges, or PCI-DSS Level 1 card tokenization vault are implemented. Card tokens in requests are opaque test strings.
2. **Single-currency per intent:** No foreign exchange (FX) conversion or multi-currency ledger revaluation; `payment_intent.currency` matches ledger postings directly.
3. **Polling outbox vs CDC:** Outbox uses PostgreSQL `SKIP LOCKED` polling rather than Debezium WAL streaming—sufficient and simpler for a single-DB modular monolith, with predictable polling latency (`~500ms–1s`).
4. **In-memory/single-node simulator state:** The FastAPI PSP simulator stores its idempotency/payment ledger in memory for deterministic test speed; restarting the simulator clears simulated PSP state.
