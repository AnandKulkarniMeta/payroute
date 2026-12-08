# PayRoute — Architecture & Design Decisions Log

This document records significant engineering decisions, alternatives considered, and trade-offs across PayRoute's phases.

---

## 2026-12-04 — Phase 0 / Phase 1 Foundation Decisions

### DD-001: Modular Monolith with Shared PostgreSQL ACID Boundary
- **Decision:** Build PayRoute as a modular monolith (`api`, `admin`, `intent`, `routing`, `psp`, `webhook`, `ledger`, `common`) backed by a single PostgreSQL 16 database. The resolver is implemented in the `intent` module; the outbox remains deferred.
- **Alternatives Considered:** Separate microservices (`intent-service`, `ledger-service`, `psp-gateway`).
- **Trade-Offs:**
  - *Pros:* State changes, audit transitions, webhook event records, and double-entry ledger postings commit atomically in one local database transaction without sagas or 2PC. Zero internal network latency or serialization overhead.
  - *Cons:* All modules share a single deployment unit and database connection pool, requiring strict package boundaries and transaction discipline (never holding DB connections across external PSP HTTP calls).

### DD-002: All PSP HTTP 5xx Responses Map to `UNKNOWN`
- **Decision:** In the SimPSP adapter, any HTTP `5xx` response (`500`, `502`, `503`, `504`) from a PSP—not only socket read timeouts—is classified as `UNKNOWN`, never as a definite failure (`FAILED`).
- **Context & Conflict Resolution:** Earlier Phase 0 notes suggested transient `502`/`503` retries and failover. That is unsafe: a PSP proxy or server can commit a charge and crash before flushing the HTTP response, returning `502`/`503`.
- **Trade-Offs:**
  - *Pros:* Eliminates double-charge risk on ambiguous server errors; enforces the core invariant ("at most one successful capture per intent").
  - *Cons:* Slightly higher volume routed through the Phase 5 `UNKNOWN` resolver instead of immediate failover.

### DD-003: Concurrent In-Flight `confirm` Returns `409 Conflict` (`confirm_in_progress`)
- **Decision:** When `POST /v1/payment-intents/{id}/confirm` arrives while another request already holds the intent in `ROUTED` or `AUTH_PENDING`, PayRoute returns `409 Conflict` (`application/problem+json`, `errorCode: "confirm_in_progress"`). Once settled, repeats do not call the PSP again; `AUTHORISED` and `FAILED` return 200, while `UNKNOWN` returns 202.
- **Alternatives Considered:** Returning `202 Accepted` for in-flight requests.
- **Trade-Offs:**
  - *Pros:* `409` unambiguously tells the caller that a *different* request already owns the in-flight execution and they should poll `GET /v1/payment-intents/{id}` rather than assuming their request triggered async work.
  - *Cons:* Client retry logic must treat `409 confirm_in_progress` as "poll status" rather than an error.

### DD-004: Dual Authentication (`Bearer` JWT + `X-API-Key`) with Strict Conflict Rejection
- **Decision:** Support stateless HS256 JWT (`Authorization: Bearer`) for `MERCHANT`, `OPS`, `FINANCE`, and `ADMIN`, plus `X-API-Key` for `MERCHANT`. Sending **both** headers simultaneously is rejected with `400 Bad Request`. API keys are stored only as SHA-256 hashes (unique-indexed, constant-time comparison) and never logged. Non-`ACTIVE` merchants are rejected under both methods.
- **Alternatives Considered:** JWT-only for all callers, or `X-API-Key` only for merchants.
- **Trade-Offs:**
  - *Pros:* Matches real payment-gateway ergonomics (`X-API-Key` for merchant server-to-server integration, JWT for internal dashboards/ops) while also allowing `MERCHANT` JWT tokens.
  - *Cons:* Two auth paths to test thoroughly; mitigated by explicit unit/integration tests for every role, inactive merchant rejection, cross-tenant `404` isolation, and dual-header `400`.
  - *Production Note:* HS256 with a shared env secret is used for local/portfolio simplicity; production deployments should use asymmetric keys (RS256/EdDSA via JWKS) with automated key rotation.

### DD-005: Flyway Migration Isolation (`db/migration` vs. `db/dev`)
- **Decision:** Schema migrations live in `classpath:db/migration` (`V1__...`) and run in all profiles (`dev`, `test`, `prod`). Development seed data lives in `classpath:db/dev` (`V1000__seed_dev_data.sql`) and loads **only** under `dev`/`local` profiles.
- **Alternatives Considered:** Putting seed data in `V2__...` inside `db/migration`.
- **Trade-Offs:**
  - *Pros:* Keeps development seed data isolated from schema migrations and ensures `test` and `prod` databases never accidentally contain insecure dev API keys.
  - *Cons:* Later schema migrations can have versions below the already-applied `V1000` dev seed. Only the `dev` profile enables Flyway out-of-order migrations for that upgrade path; `test` and `prod` remain sequential and exclude `classpath:db/dev` (guarded by an automated profile test).

### DD-006: Per-Module Persistence (`JPA` + `JdbcTemplate`)
- **Decision:** Use Spring Data JPA repositories for payment intents, attempts, merchant records, state transitions, and routing rules. Use `JdbcTemplate` for atomic idempotency writes, confirm/capture settlement, the append-only ledger, webhook processing, and admin webhook-event queries. Both share Spring's transaction manager.
- **Trade-Offs:**
  - *Pros:* Clean domain modeling where ORM shines, paired with predictable, bulk-friendly, injection-safe SQL where locking or append-only invariants matter.
  - *Cons:* Developers must ensure JPA flushes before `JdbcTemplate` reads/references newly persisted JPA rows within the same transaction.

## 2026-12-05 — Phase 2 Decisions

### DD-007: Two Short Transactions Around a PSP Call
- **Decision:** `confirm` uses a first short `TransactionTemplate` transaction to conditionally claim a `CREATED` intent, insert its `PENDING` AUTH attempt and audit transitions. It calls the PSP after that transaction has committed. A second short transaction conditionally settles the intent, updates the attempt and records the final transition.
- **Reasoning:** A database connection/transaction must not be held across network I/O. The conditional state/version update chooses one concurrent caller; the partial unique index on pending AUTH attempts provides an independent database backstop.
- **Trade-Offs:** A process crash after transaction 1 leaves `AUTH_PENDING` plus a `PENDING` attempt. Further confirms return `409 confirm_in_progress` and do not call a PSP again; the Phase 5 resolver later recovers such attempts.

```text
Merchant       Confirm API               PostgreSQL             SimPSP
   |                |                        |                     |
   |-- confirm ---->|                        |                     |
   |                |-- Tx 1: CAS claim ---->|                     |
   |                |   pending attempt      |                     |
   |                |   CREATED->ROUTED      |                     |
   |                |   ROUTED->AUTH_PENDING |                     |
   |                |<-- commit -------------|                     |
   |                |-- authorize (no DB transaction) ------------>|
   |                |<-- result / timeout --------------------------|
   |                |-- Tx 2: CAS settle ---->|                     |
   |                |   update attempt       |                     |
   |                |   append transition    |                     |
   |                |<-- commit -------------|                     |
   |<-- response ---|                        |                     |
```

### DD-008: Deterministic PSP Idempotency and Canonical Request Bytes
- **Decision:** The one authorization attempt stores `payroute-{intentId}-auth-{attemptNo}` before the PSP call. The JSON body is serialized in the fixed field order `reference`, `amount_minor`, `currency`; `request_hash` hashes those exact bytes.
- **Reasoning:** Reconstructing the same attempt later must reproduce the same key and payload. The simulator also enforces key/payload matching and returns the stored authorization immediately for a matching replay.
- **Trade-Offs:** Phase 2 makes no retries or failover attempts. An ambiguous result remains `UNKNOWN`, never permission to try a different PSP.

### DD-009: PSP Result Classification
- **Decision:** Classification is centralized in `PspOutcomeClassifier`; only `Declined` and `RejectedBeforeSend` are definite failures. Every 5xx and read/request timeout is `Unknown`.

| PSP response / exception | Adapter result | Reason |
| --- | --- | --- |
| HTTP 200, valid `approved` body | `Approved(pspRef)` | Explicit successful authorization response. |
| HTTP 200, valid `declined` body | `Declined(code)` | Explicit definite decline. |
| HTTP 200, malformed, missing, or unknown response fields/status | `Unknown(malformed_response)` | Cannot trust an incomplete success response. |
| HTTP 400 or 422 | `RejectedBeforeSend` | PSP rejected the supplied request. |
| HTTP 401 or 403 | `RejectedBeforeSend` (ERROR log) | Credentials/configuration fault; request was rejected. |
| HTTP 409 | `Unknown` (ERROR log) | Idempotency conflict indicates a PayRoute defect; do not retry elsewhere. |
| HTTP 429 | `RejectedBeforeSend` | PSP explicitly refused to process this request. |
| Any HTTP 5xx | `Unknown(http_5xx)` | PSP may have performed the authorization before failing. |
| Other 1xx, 3xx, or unlisted 4xx | `Unknown` | No contract-defined definite outcome. |
| `ConnectException`, `UnknownHostException`, `HttpConnectTimeoutException` | `RejectedBeforeSend` | The request could not be sent/connection not established. Connect-timeout subclass is checked before its `HttpTimeoutException` parent. |
| SSL handshake failure | `RejectedBeforeSend` | TLS negotiation precedes sending the request. |
| Other `HttpTimeoutException` | `Unknown(read_timeout)` | Request may have reached and been processed by the PSP. |
| `IOException` after send, e.g. connection reset | `Unknown` | The remote side may already have processed the request. |
| `InterruptedException` | `Unknown`; restore interrupt flag | Interruption does not establish whether the PSP processed it. |
| Any other exception | `Unknown` | Fail closed when outcome cannot be proven. |

Capture uses the same classifier and preserves the rows above, with these
operation-specific HTTP responses:

| PSP response (`CAPTURE`) | Adapter result | Reason |
| --- | --- | --- |
| HTTP 404 | `Unknown` (ERROR log) | The stored authorization reference is missing at the PSP, indicating a PayRoute invariant violation. |
| HTTP 409 (`not_capturable` or `already_captured`) | `Unknown` (ERROR log) | The PSP state conflicts with PayRoute's authorization/capture history; do not retry elsewhere. |
| HTTP 422 | `RejectedBeforeSend` (ERROR log) | The capture request was rejected; an amount mismatch indicates a PayRoute bug. |
| Any other HTTP response or transport exception | Same classification as the corresponding authorization row above | Capture must keep the same conservative handling for ambiguous network outcomes. |

`CaptureRequest` sends only the stored full amount as canonical JSON
(`{"amount_minor":N}`); its request hash is computed from those exact bytes.
The PSP authorization ID and deterministic capture idempotency key are carried
separately from the request body.

### DD-010: Confirmation Responses and No Extra Idempotency Header
- **Decision:** A confirm is anchored to the existing intent and its state/version, so the endpoint needs no caller-supplied `Idempotency-Key`. `AUTHORISED` and `FAILED` return 200; `UNKNOWN` returns 202; `ROUTED`/`AUTH_PENDING` repeats return 409 `confirm_in_progress`; other states return 409 `invalid_state`.
- **Reasoning:** The attempt key is deterministic and internal, while the database allows at most one pending AUTH attempt per intent. The intent ID is also the merchant's durable handle for polling an unknown outcome.
- **Trade-Offs:** 202 means the outcome remains unresolved, not that a background Phase 2 worker will settle it. Merchants must not create another intent for the same order while the result is unknown.

### DD-011: Routing and No-Route Handling
- **Decision:** Active rules are evaluated in ascending priority and UUID order. Optional criteria include currency, inclusive minor-unit bounds, merchant ID, payment method and bank code. Only the first PSP in the chosen rule is used in this phase. The dev seed adds an INR-only `simpsp` rule and disables the old catch-all rule.
- **Reasoning:** Deterministic ordering and explicit criteria make routing reproducible. A missing rule or unregistered adapter moves `CREATED -> FAILED` with `failure_code=no_route`, no attempt, and no PSP call; this transition is permitted only with cause `no_route`.
- **Trade-Offs:** More PSPs in `psp_order`, routing health, failover, and adaptive/bandit selection are deferred.

### DD-012: Simulator, Timeout Budget, and Deferred Work
- **Decision:** The simulator uses deterministic SHA-256-derived values and in-memory state, and runs exactly one Uvicorn worker. The default merchant-facing confirm budget is 5 seconds; connect 1 second + read 3 seconds + 500 ms safety margin must be less than or equal to it. Tests use deadline 2 seconds, connect 500 ms and read 1 second.
- **Reasoning:** One worker keeps key check/insert atomic within the event loop. The time budget gives clients a documented target and leaves margin after the PSP read timeout.
- **Trade-Offs:** The confirm deadline is not enforced as a server-side cutoff; clients should set their own timeout above it. Simulator restart clears records and counters. At the Phase 2 snapshot, capture, webhooks, and ledger were deferred and were implemented in later phases. Refunds, outbox notifications, retries, failover, circuit breaker, and the unknown-outcome resolver remain deferred.

### DD-013: Ledger Immutability Layers
- **Decision:** Ledger tables use least-privilege application grants, PostgreSQL foreign keys, and append-only triggers. The application role receives only SELECT and INSERT on ledger tables, so UPDATE, DELETE, and TRUNCATE are denied; foreign keys protect referenced rows; triggers reject owner-level row mutation and supported TRUNCATE statements. Mutable payment tables receive only the additional operations needed by the request flows.
- **PostgreSQL Behavior:** A direct owner `TRUNCATE account` or `TRUNCATE ledger_entry` is rejected by PostgreSQL's native foreign-key dependency check before the table's BEFORE TRUNCATE trigger executes. Tests and the demo must report this as a native FK refusal, not as an append-only trigger error. `TRUNCATE posting` and multi-table/cascade attempts are separately checked against the append-only triggers.
- **Trade-Offs:** These layers protect against application mistakes and an application-level compromise, not a malicious database owner or superuser, who can alter privileges, constraints, or triggers. External audit and backups remain necessary in a real system.

### DD-017: Separate Database Roles
- **Decision:** PayRoute uses the `payroute` database owner for Flyway and a non-owner `payroute_app` role for application traffic. The runtime role can read merchants and routes, mutate payment intents/attempts/idempotency records, append transition and ledger rows, and read the derived balance view. It receives no DDL or ledger mutation privileges.
- **Provisioning:** Compose initializes the runtime role on a new database volume. Integration tests bootstrap the same restricted role and connect separately as the owner only for fixture setup and owner-level trigger checks. Deployments outside Compose must provision both roles and apply the V7 grants before starting PayRoute.
- **Trade-Offs:** The Compose init script runs only when PostgreSQL initializes a new data directory. Existing volumes require a one-time execution of the role-provisioning script before the new application container can connect.


### DD-014: Immutable Ledger Posting Contract
- **Decision:** Ledger writes run only inside an existing transaction (`MANDATORY`). Entries and postings are inserted once; reversals append a new entry that mirrors a capture's lines rather than mutating it. Missing accounts are created lazily from the supported PSP receivable and merchant payable account-code prefixes.
- **Idempotency:** The SHA-256 content hash includes the idempotency key, intent ID, entry type, currency, reason, reversal reference, and ordered posting lines. It excludes `effective_at` and `created_at`; a retry with the same key and content returns the original entry and its original timestamps, while changed content raises `ledger_idempotency_conflict`.
- **Time Contract:** An omitted `effectiveAt` defaults to the injected UTC `Clock`. Explicit effective timestamps may be backdated but cannot be later than the current clock instant. `created_at` always comes from that clock.
- **Validation:** Before database writes, the service checks line count, positive amounts, currency/account-code agreement, balanced totals with overflow detection, and the reversal reference shape. PostgreSQL's deferred constraints remain the final balance and append-only backstop.
- **Trade-Offs:** The initial chart is intentionally limited to PSP receivables and merchant payables. This slice does not yet include settlement, fees, or additional account classes.

### DD-015: Capture Failure Rollback Guard
- **Decision:** `CAPTURE_PENDING -> AUTHORISED` is permitted only through the state-transition service when the actor is exactly `capture-flow` and the cause is `capture_failed` or `capture_not_sent`. The edge remains absent from the general transition table and monotonic progression rules; every other cause or actor is rejected.
- **Concurrency Guard:** V6 adds a partial unique index allowing at most one `PENDING` CAPTURE attempt per intent; terminal attempts do not block later captures. V5 remains unchanged.
- **Deferred Database Protections:** State-transition legality is currently enforced by the application state machine, not a database transition trigger. The existing `state_transition` table also lacks TRUNCATE protection. Both protections remain deferred; this phase does not change the existing schema for them.

### DD-016: Atomic Full Capture
- **Decision:** Capture is accepted only from `AUTHORISED` and uses the PSP/reference from the successful AUTH attempt. A short transaction records `CAPTURE_PENDING` and its `PENDING` attempt; the PSP call runs outside the transaction; a second transaction records the result and, on success, commits `CAPTURED`, the captured attempt reference, audit transition, and balanced ledger entry together.
- **Outcome Handling:** A definite capture decline or request rejection returns the intent to `AUTHORISED` using the DD-015 guard. An ambiguous result moves it to `UNKNOWN`; repeated capture calls do not call the PSP again. A definite failure permits a new sequential capture attempt with a distinct deterministic idempotency key.
- **Trade-Offs:** Only full capture is supported. Partial capture, automatic retry, and unknown-outcome resolution are deferred. A process crash after recording a pending attempt requires the future resolver; the system does not guess whether the PSP processed it.

### DD-018: Store Only Verified Webhook Events as Immutable Rows
- **Decision:** The webhook-event migration stores only correctly signed events. The processor determines the final processing outcome before inserting one immutable row, then inserts that row in the same transaction as any state and ledger effects. Duplicate `(psp, event_id)` deliveries create no second row and return `DUPLICATE` only as a response value.
- **Reasoning:** Persisting an invalid event would let an attacker claim an event ID before the real PSP message arrives, causing the later valid event to be rejected by the unique constraint. Invalid signatures therefore produce no row. Migrations V1–V6 contain no `signature_valid` column to preserve; no such column is added because only verified events can enter this table.
- **Database Protections:** `payroute_app` receives only `SELECT` and `INSERT`; an append-only trigger rejects row-level `UPDATE` and `DELETE`. Processing outcome and timestamps are supplied on the initial insert, so the handler never needs to update the event row.

### DD-019: Scope Webhook State Transitions and Reconcile Settlement Races
- **Decision:** Webhook transitions record actor `webhook` and named causes. The attempt operation selects the meaning of `UNKNOWN -> AUTHORISED`: `auth_confirmed_by_webhook` resolves authorization, while `capture_failed` rolls a capture back to its authorized state. `CAPTURE_PENDING -> AUTHORISED` remains absent from the general transition table and is allowed only for the existing capture-flow rollback causes or the webhook capture-failure cause.
- **Concurrency:** Confirm and capture retain their two-transaction flow around the PSP call. If a webhook wins the second transaction's conditional update and reaches the exact state the synchronous result would have produced, the flow logs at INFO and returns the persisted state. It does not update the attempt again or post another ledger entry.
- **Trade-Offs:** A stale or contradictory webhook remains a conflict; only matching final states are treated as a lost race.
- **Trade-Offs:** Rejected signature attempts are represented by logs and metrics, not durable event rows. The event table protects against runtime-role mutation, not a database owner or superuser who can change grants or triggers.

### DD-020: Resolver Checks the Original Provider Before a Same-Key Replay
- **Decision:** The resolver leases pending/unknown attempts using `FOR UPDATE SKIP LOCKED`, then calls the stored provider's status endpoint with the persisted idempotency key. A final result is reconciled through the same webhook decision/applier path. It resends only after a structured `not_found` response and a minimum-age grace period; malformed or unavailable status responses are never proof that no operation exists.
- **Crash recovery:** A stale `AUTH_PENDING` or `CAPTURE_PENDING` intent is first moved to `UNKNOWN` with actor `resolver`. Resolution is bounded by an unresolved window; attempts beyond it move to `MANUAL_REVIEW`, which currently has no operator workflow.
- **Retry safety:** Before same-key authorization or capture resend, the resolver reconstructs the canonical request and compares its hash to the stored request hash. A mismatch blocks the resend. PSP calls occur outside database transactions, and state, attempt, audit, and ledger changes are applied transactionally.
- **Trade-Offs:** A provider that is unavailable for enquiries can leave an intent `UNKNOWN` until manual review. The resolver is a bounded recovery mechanism, not proof of settlement and not a substitute for provider reconciliation procedures.

### DD-021: Fail Over Authorization Only on a Definite Pre-Send Result
- **Decision:** The first matching routing rule supplies an ordered provider list. PayRoute may proceed to the next provider only when the current authorization result is `RejectedBeforeSend`, after persisting the rejected attempt. Declines and `UNKNOWN` outcomes do not fail over. Capture remains bound to the provider that authorized the payment.
- **Trade-Offs:** A definite connection refusal or explicit request rejection can safely use another provider, but stricter classification can lower availability when the true outcome cannot be proven. Every attempt retains its own provider and deterministic idempotency key.

### DD-022: Circuit Breakers Are Per Provider and Do Not Change Outcome Semantics
- **Decision:** Each provider has an independent count-based breaker with configurable minimum calls, failure threshold, open wait, and half-open probes. Explicit approvals/declines and a definite status `not_found` count as successful provider responses; ambiguous outcomes and unavailable calls count as failures. An open breaker produces a local `RejectedBeforeSend` without making a network call.
- **Observability:** The OPS/ADMIN PSP health endpoint exposes breaker state, call counts, unresolved backlog, failover count, and resolver outcome counters.
- **Trade-Offs:** Breakers reduce calls to unhealthy providers but do not establish whether an earlier request was processed. The UNKNOWN resolver still checks the original provider and never treats an open breaker as proof of failure.

## Deferred work and implementation prerequisites

The README roadmap groups the remaining items below into proposed Phases 6–8.
They are not implemented in the current repository.

- **Refunds:** Define full/partial refund states, provider idempotency,
  authorization and capture references, per-intent limits, and immutable
  compensating ledger entries. A refund must not edit the original capture.
- **Transactional outbox and merchant notifications:** Add an outbox table
  written in the same transaction as the payment change, a separately
  bounded publisher, delivery authentication, event versioning, consumer
  deduplication, and observable retry behavior.
- **Manual review queue:** Provide an authenticated OPS workflow with
  explicit permitted resolutions, reason capture, immutable audit records,
  and concurrency checks. Operators must not bypass the state machine or
  ledger service.
- **Rate limiting:** Define per-merchant and per-endpoint budgets, a
  distributed limiter suitable for multiple app instances, safe keying,
  `429` semantics, and metrics that do not expose credentials.
- **IP allowlisting:** Define per-provider CIDR configuration, trusted proxy
  handling, IPv4/IPv6 behavior, and deployment-safe updates. Do not treat
  network location as a replacement for signature verification.
- **mTLS:** Establish certificate issuance, trust roots, expiry monitoring,
  rotation and revocation procedures, and separate inbound-provider from
  outbound-provider trust.
- **Signing-secret rotation endpoints:** The verifier can accept multiple
  configured secrets, but runtime secret management is not implemented.
  Add an authenticated, audited rotation workflow, a defined overlap window,
  secure secret storage, and removal of retired secrets.
- **Dead-letter queues:** Define which exhausted failures are retained,
  secure payload handling, replay authorization, bounded redelivery,
  deduplication, retention, and operator visibility before adding a queue.
- **Adaptive/ML routing:** Collect representative and consented data; define
  offline evaluation and baselines; measure calibration and bias; keep
  decisions explainable and advisory until independently validated; and
  retain deterministic routing as a safety fallback.

The following Phase 3 gaps remain intentionally unchanged: the database does
not enforce the central state-transition table, and `state_transition` has no
TRUNCATE protection. Application checks are not equivalent to database-level
enforcement; both protections require separate migrations and owner/runtime
role tests.
