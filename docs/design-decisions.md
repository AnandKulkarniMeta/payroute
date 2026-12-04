# PayRoute — Architecture & Design Decisions Log

This document records significant engineering decisions, alternatives considered, and trade-offs across PayRoute's phases.

---

## 2026-12-04 — Phase 0 / Phase 1 Foundation Decisions

### DD-001: Modular Monolith with Shared PostgreSQL ACID Boundary
- **Decision:** Build PayRoute as a modular monolith (`api`, `admin`, `intent`, `routing`, `psp`, `webhook`, `ledger`, `outbox`, `resolver`, `common`) backed by a single PostgreSQL 16 database.
- **Alternatives Considered:** Separate microservices (`intent-service`, `ledger-service`, `psp-gateway`).
- **Trade-Offs:**
  - *Pros:* State changes, audit transitions, double-entry ledger postings, and outbox events commit atomically in one local database transaction without sagas or 2PC. Zero internal network latency or serialization overhead.
  - *Cons:* All modules share a single deployment unit and database connection pool, requiring strict package boundaries and transaction discipline (never holding DB connections across external PSP HTTP calls).

### DD-002: All PSP HTTP 5xx Responses Map to `UNKNOWN`
- **Decision:** In `PspAdapter` outcome classification (Phase 2), any HTTP `5xx` response (`500`, `502`, `503`, `504`) from a PSP—not only socket read timeouts—is classified as `UNKNOWN`, never as a definite failure (`FAILED`).
- **Context & Conflict Resolution:** Earlier Phase 0 notes suggested transient `502`/`503` retries and failover. That is unsafe: a PSP proxy or server can commit a charge and crash before flushing the HTTP response, returning `502`/`503`.
- **Trade-Offs:**
  - *Pros:* Eliminates double-charge risk on ambiguous server errors; enforces the core invariant ("at most one successful capture per intent").
  - *Cons:* Slightly higher volume routed through the Phase 5 `UNKNOWN` resolver instead of immediate failover.

### DD-003: Concurrent In-Flight `confirm` Returns `409 Conflict` (`confirm_in_progress`)
- **Decision:** When `POST /v1/payment-intents/{id}/confirm` arrives while another request already holds the intent in `ROUTED` or `AUTH_PENDING`, PayRoute returns `409 Conflict` (`application/problem+json`, `errorCode: "confirm_in_progress"`). Once settled in `AUTHORISED`, `FAILED`, or `UNKNOWN`, repeated `confirm` calls return `200 OK` with the current state without calling the PSP again.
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
  - *Pros:* Prevents version collisions with future Phase 2–6 schema migrations (`V2`, `V3`, ...) and ensures `test` and `prod` databases never accidentally contain insecure dev API keys.
  - *Cons:* Requires configuring `spring.flyway.locations` per profile (guarded by an automated profile test).

### DD-006: Per-Module Persistence (`JPA` + `JdbcTemplate`)
- **Decision:** Use Spring Data JPA for `intent`, `admin`, `webhook`, and `outbox` aggregates (leveraging `@Version` optimistic locking), and `JdbcTemplate` for `idempotency_record` (atomic SQL / unique-constraint handling) and upcoming `ledger`, `resolver` (`SKIP LOCKED`), and `routing` health upserts. Both share Spring's `JpaTransactionManager`.
- **Trade-Offs:**
  - *Pros:* Clean domain modeling where ORM shines, paired with predictable, bulk-friendly, injection-safe SQL where locking or append-only invariants matter.
  - *Cons:* Developers must ensure JPA flushes before `JdbcTemplate` reads/references newly persisted JPA rows within the same transaction.
