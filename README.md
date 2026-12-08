# PayRoute MVP

PayRoute is a payment-orchestration teaching project. It accepts a merchant
payment request, records each operation before contacting a provider, and
avoids retrying an ambiguous request where doing so could charge a customer
twice. Phases 1–5 include payment intents, two simulated providers, safe
authorization failover, per-provider circuit breakers, full capture, a
double-entry ledger, signed webhooks, and an UNKNOWN-outcome resolver.

**No real payment network or PSP is called.** SimPSP is an in-memory simulator
with synthetic data; this is not production payment software.

## Architecture

```mermaid
flowchart LR
    M[Merchant] -->|REST and API key| API[PayRoute API and authentication]
    OPS[Operations] -->|JWT| Admin[Admin read API]
    API --> Intent[Intent and state machine]
    Intent --> Routing[Ordered provider routing]
    Intent --> Adapter[SimPSP adapters]
    Adapter -->|HTTP| Sim[Two independent simulators]
    Sim -->|Signed webhook POST| Hook[Provider webhook endpoints]
    Hook --> Processor[Webhook decision and transaction processor]
    Processor --> Intent
    Resolver[Bounded UNKNOWN resolver] -->|Original provider status enquiry| Sim
    Breaker[Per-provider circuit breakers] --> Adapter
    Intent --> DB[(PostgreSQL 16)]
    Processor --> DB
    Ledger[Append-only capture ledger] --> DB
    Admin --> DB
```

The Java/Spring application is a modular monolith. PostgreSQL is the shared
transaction boundary for intent state, attempts, audit transitions, webhook
events, resolver leases, and ledger postings. The app uses the restricted
`payroute_app` role; Flyway uses the database owner. Each Python/FastAPI
simulator runs as one Uvicorn worker and keeps its records and counters in memory.

## Payment state machine

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> ROUTED
    CREATED --> FAILED: no_route
    CREATED --> CANCELLED
    ROUTED --> AUTH_PENDING
    ROUTED --> CANCELLED
    AUTH_PENDING --> AUTHORISED
    AUTH_PENDING --> FAILED
    AUTH_PENDING --> CAPTURED
    AUTH_PENDING --> UNKNOWN
    AUTHORISED --> CAPTURE_PENDING
    AUTHORISED --> CANCELLED
    CAPTURE_PENDING --> CAPTURED
    CAPTURE_PENDING --> FAILED
    CAPTURE_PENDING --> UNKNOWN
    CAPTURE_PENDING --> AUTHORISED: capture failure rollback
    UNKNOWN --> AUTHORISED: authorization confirmed or capture failed
    UNKNOWN --> FAILED: authorization declined
    UNKNOWN --> CAPTURED: capture confirmed
    UNKNOWN --> MANUAL_REVIEW
    FAILED --> ROUTED: retryable authorization failure
    MANUAL_REVIEW --> AUTHORISED
    MANUAL_REVIEW --> CAPTURED
    MANUAL_REVIEW --> FAILED
```

Every transition is checked by the central `PaymentStateMachine` and recorded
with an actor and cause. The capture rollback edge is scoped to the existing
capture-flow causes or the webhook capture-failure cause; it is not a general
transition. `UNKNOWN` has the same rank for authorization and capture (rank
35), so webhook movement out of it is governed by the attempt operation and
the actor/cause, not by comparing ranks alone. The `MANUAL_REVIEW` state is
present in the state model; a review queue and operator workflow are not.

An authorization or capture is persisted as pending in a short transaction,
sent to SimPSP outside the database transaction, and settled in a second short
transaction. A timeout or any PSP 5xx is ambiguous and becomes `UNKNOWN`.
PayRoute does not retry an ambiguous operation on another provider.

## Webhook sequence

```mermaid
sequenceDiagram
    participant Merchant
    participant API as PayRoute API
    participant DB as PostgreSQL
    participant PSP as SimPSP simulator
    participant Hook as Webhook controller and processor

    Merchant->>API: Confirm or capture
    API->>DB: Commit pending attempt and state
    API->>PSP: Send request outside transaction
    PSP-->>API: Timeout after processing
    API->>DB: Record UNKNOWN
    API-->>Merchant: 202 UNKNOWN
    PSP->>PSP: Create event and sign exact body bytes
    PSP->>Hook: POST event with X-Sim-Signature
    Hook->>Hook: Verify timestamp and HMAC before parsing JSON
    Hook->>DB: Match attempt and compute decision
    Hook->>DB: Insert immutable event with unique (psp, event_id)
    alt New applicable event
        Hook->>DB: Conditional state and attempt updates
        Hook->>DB: Append transition and, for capture, balanced ledger entry
    else Duplicate event
        Hook->>DB: No second event or payment effect
    end
    DB-->>Hook: Commit all changes or roll back all changes
    Hook-->>PSP: 200 processed outcome or DUPLICATE
    Merchant->>API: Read payment intent
    API->>DB: Read current state and transition history
    DB-->>Merchant: AUTHORISED or CAPTURED
```

Only correctly signed, schema-valid notifications enter the event table.
Processing outcomes include `APPLIED`, `ALREADY_APPLIED`,
`IGNORED_INFORMATIONAL`, `UNMATCHED`, `MISMATCH`, and `CONFLICT`. A duplicate
returns `DUPLICATE` as a response value and creates no second stored row.
The event insert, conditional payment update, transition, and capture ledger
post share one transaction. Invalid signatures are not stored, preventing
event-ID poisoning.

## Ledger model

```mermaid
erDiagram
    PAYMENT_INTENT ||--o{ LEDGER_ENTRY : records
    LEDGER_ENTRY ||--|{ POSTING : contains
    ACCOUNT ||--o{ POSTING : receives
    LEDGER_ENTRY o|--o| LEDGER_ENTRY : reverses

    PAYMENT_INTENT {
        UUID id PK
    }
    LEDGER_ENTRY {
        UUID id PK
        TEXT idempotency_key UK
        UUID intent_id FK
        TEXT entry_type
        CHAR currency
        INT line_count
        TIMESTAMPTZ effective_at
    }
    POSTING {
        UUID id PK
        UUID entry_id FK
        INT line_no
        UUID account_id FK
        BIGINT debit_minor
        BIGINT credit_minor
    }
    ACCOUNT {
        UUID id PK
        TEXT code UK
        TEXT type
        CHAR currency
    }
```

Amounts are `BIGINT` minor units. A successful full capture debits the PSP
receivable and credits the merchant payable for the same amount. PostgreSQL
checks complete sequential posting lines and equal total debits and credits
at commit. Entries and postings are append-only, and a partial unique index
permits at most one capture ledger entry per intent. Reversals can be
represented by append-only entries, but a refund API and refund flow are not
implemented.

## Quick start

Prerequisites: JDK 21, Docker with Compose, and Git. Python 3 is needed to run
the simulator test suite and demo helpers.

1. Copy the local development settings:

   ```powershell
   Copy-Item .env.example .env
   ```

   The example contains **insecure, development-only** database credentials,
   JWT/webhook secrets, and a seeded merchant API key. Never reuse them outside
   a local development environment.

2. Start the entire stack:

   ```powershell
   $env:PAYROUTE_PORT = '8090'
   docker compose up --build --detach
   ```

   PayRoute is available at `http://localhost:<PAYROUTE_PORT>`; set
   `PAYROUTE_PORT` in the environment or `.env` to change only the host-facing
   port. The
   simulator target stays on the Compose network at
   `http://app:8080/v1/webhooks/simpsp`.

3. Check health and API documentation:

   ```powershell
   $apiUrl = "http://localhost:$env:PAYROUTE_PORT"
   curl.exe --fail "$apiUrl/actuator/health"
   ```

   Swagger UI is at `$apiUrl/swagger-ui.html`. The simulator health endpoint
   is `http://localhost:8000/health` unless `SIMULATOR_PORT` is changed.

To run from a fresh local database volume, first run `docker compose down -v`.
This removes the Compose PostgreSQL volume and its local data.

For a merchant request, use the development API key from `.env` without
printing it:

```powershell
$apiUrl = "http://localhost:$env:PAYROUTE_PORT"
$apiKey = (Get-Content .env | Where-Object { $_ -like 'PAYROUTE_API_KEY=*' }) -replace '^PAYROUTE_API_KEY=', ''
curl.exe --fail --request POST "$apiUrl/v1/payment-intents" `
  --header "X-API-Key: $apiKey" `
  --header 'Idempotency-Key: order-1001' `
  --header 'Content-Type: application/json' `
  --data '{"amountMinor":25000,"currency":"INR","paymentMethod":"UPI"}'
Remove-Variable apiKey
```

Creation requires an `Idempotency-Key`. Confirm and capture use the existing
intent ID as their idempotency anchor and do not accept a client
`Idempotency-Key`. Capture is full-amount only. For `UNKNOWN`, poll the
intent; do not create another intent for the same order or retry the PSP
operation. The resolver checks the original provider first and only replays
the same idempotency key after that provider explicitly reports not found and
the configured grace period has elapsed.

## API reference

| Method and path | Access | Purpose and typical response |
| --- | --- | --- |
| `POST /v1/payment-intents` | `MERCHANT` | Create or replay an intent; requires `Idempotency-Key`; returns `201`. |
| `GET /v1/payment-intents/{id}` | `MERCHANT`, `OPS`, `FINANCE`, `ADMIN` | Read state and transition history; merchants are scoped to their own merchant ID. |
| `POST /v1/payment-intents/{id}/confirm` | `MERCHANT` | Request authorization; `200` for definite result, `202` for `UNKNOWN`, `409` for in-progress/invalid state. |
| `POST /v1/payment-intents/{id}/capture` | `MERCHANT` | Capture the full authorized amount; `200` for definite result, `202` for `UNKNOWN`, `409` for in-progress/invalid state. |
| `POST /v1/webhooks/{psp}` | Provider HMAC signature | Accept signed events from `simpsp` and `simpsp2`. Invalid signature `401`, malformed payload `400`, duplicate/processed event `200`. |
| `GET /v1/admin/webhook-events` | `OPS`, `ADMIN` | Newest-first, paginated event history; filters: `outcome`, `intentId`, `from`, `to`, `page`, `size` (1–100). |
| `GET /v1/admin/psp-health` | `OPS`, `ADMIN` | Provider circuit-breaker state, unresolved backlog, failover count, and resolver outcome counters. |

Merchant authentication uses `X-API-Key`; internal roles use a Bearer JWT.
Supplying both authentication headers is rejected. The webhook endpoint is
authenticated by its HMAC signature and is the only public payment API path.

The simulator has separate local/test control endpoints, including
`POST /sim/config`, `POST /sim/reset`, `GET /sim/stats`,
`GET /sim/webhooks/events`, and `GET /sim/webhooks/events/{event_id}/delivery`.
They are simulator controls, not PayRoute payment endpoints. Hold mode exposes
a signed event for deterministic manual delivery; push mode sends real HTTP
requests from the simulator container to PayRoute.

## Configuration

Copy `.env.example` to `.env`. Credential values in the example are insecure
development placeholders, not production secrets.

| Variable | Local example / default | Purpose |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | `dev` | Enables the development seed profile. Do not use in production. |
| `PAYROUTE_PORT` | `.env.example` default `8090` | Host port mapped to the fixed app container port `8080`. |
| `POSTGRES_PORT` | `5432` | Host port mapped to PostgreSQL port `5432`. |
| `SIMULATOR_PORT` | `8000` | Host port mapped to simulator port `8000`. |
| `SIMULATOR2_PORT` | `8001` | Host port mapped to the second simulator's port `8000`. |
| `SIM_TEST_MODE` | `false` | Enables test-only simulator controls when `true`; keep false for normal local use. |
| `PAYROUTE_DB_URL` | `jdbc:postgresql://postgres:5432/payroute` | Compose-network database URL. |
| `PAYROUTE_DB_USER` | `payroute_app` | Restricted runtime database role. |
| `PAYROUTE_APP_DB_PASSWORD` | insecure dev placeholder | Runtime role password, also consumed by the PostgreSQL init script. |
| `PAYROUTE_DB_PASSWORD` | Set internally from `PAYROUTE_APP_DB_PASSWORD` | Container-only datasource password; do not set separately in `.env`. |
| `PAYROUTE_FLYWAY_DB_USER` | `payroute` | Database owner used by Flyway. |
| `PAYROUTE_FLYWAY_DB_PASSWORD` | insecure dev placeholder | Owner password used by PostgreSQL and Flyway. |
| `PAYROUTE_JWT_SECRET` | insecure dev placeholder | HS256 signing secret; configure a suitably strong secret outside local development. |
| `PAYROUTE_JWT_ISSUER` | `payroute-local` | JWT issuer. |
| `PAYROUTE_API_KEY` | insecure dev seed key | Merchant key for the seeded local merchant and demos. |
| `PAYROUTE_CONFIRM_DEADLINE` | `5s` | Documented confirm timeout budget, not an enforced server cutoff. |
| `PAYROUTE_SIMPSP_BASE_URL` | `http://simulator:8000` | Simulator URL from the app container. |
| `PAYROUTE_SIMPSP_CONNECT_TIMEOUT` | `1s` | SimPSP connection timeout. |
| `PAYROUTE_SIMPSP_READ_TIMEOUT` | `3s` | SimPSP response timeout. Connect + read + 500 ms margin must fit the confirm budget. |
| `PAYROUTE_SIMPSP2_BASE_URL` | `http://simulator2:8000` | Second provider URL from the app container. |
| `PAYROUTE_SIMPSP2_CONNECT_TIMEOUT` | `1s` | Second provider connection timeout. |
| `PAYROUTE_SIMPSP2_READ_TIMEOUT` | `3s` | Second provider response timeout. |
| `SIM_WEBHOOK_SECRET` | insecure dev placeholder | Shared by the simulator signer and PayRoute verifier; at least 32 characters. |
| `SIM_WEBHOOK_TARGET_URL` | `http://app:8080/v1/webhooks/simpsp` | Simulator's container-to-container push target; do not use the host port. |
| `SIMPSP2_WEBHOOK_SECRET` | insecure dev placeholder | Shared by the second simulator signer and PayRoute verifier. |
| `SIMPSP2_WEBHOOK_TARGET_URL` | `http://app:8080/v1/webhooks/simpsp2` | Second simulator's container-to-container push target. |
| `PAYROUTE_SIMPSP_WEBHOOK_TOLERANCE` | `300s` | Accepted signature timestamp window. |
| `PAYROUTE_SIMPSP_WEBHOOK_MAX_BODY_SIZE` | `65536` | Maximum webhook body size in bytes. |
| `SERVER_PORT` | Fixed to `8080` in Compose | Container-side app port; `PAYROUTE_PORT` changes only the host mapping. |

Each webhook secret configured in a simulator must match that provider's
application verification secret; do not commit a real secret. Webhook config
in the simulator also includes `enabled`, `delivery_mode`
(`hold` or `push`), `pending_events_enabled`, pending/result delays, jitter,
duplicate/drop probabilities, retry count, and retry backoff. The secret
configured in the simulator must match `SIM_WEBHOOK_SECRET`; do not commit a
real secret. See the simulator config section in
[docs/demo-phase4.md](docs/demo-phase4.md) for a complete request shape.

## Demos

The Phase 3 demo checks capture accounting, ledger balance, database role
restrictions, append-only protections, and an ambiguous capture. The Phase 4
demo exercises signed webhook recovery and delivery edge cases. The Phase 5
demo exercises definite-failure failover, status-enquiry resolution, and
same-key recovery. Each script checks its own results and exits non-zero on
failure.

Git Bash or WSL:

```bash
PAYROUTE_PORT=8090 ./scripts/demo-phase3.sh
PAYROUTE_PORT=8090 ./scripts/demo-phase4.sh
PAYROUTE_PORT=18090 ./scripts/demo-phase5.sh
```

Windows PowerShell launchers (Git for Windows required):

```powershell
$env:PAYROUTE_PORT = '8090'
.\scripts\demo.ps1
.\scripts\demo-phase4.ps1
$env:PAYROUTE_PORT = '18090'
.\scripts\demo-phase5.ps1
```

Both demos preserve the named PostgreSQL volume unless you remove it first.
The Phase 4 and Phase 5 scripts temporarily enable test-only simulator
controls. Phase 5 uses an isolated Compose project and database volume. The
successful Phase 4 run is recorded in
[docs/demo-output-phase4.txt](docs/demo-output-phase4.txt); step-by-step
details are in [docs/demo-phase4.md](docs/demo-phase4.md). The Phase 5
walkthrough is in [docs/demo-phase5.md](docs/demo-phase5.md).

## Tests and checks

Run all Java unit, property, PostgreSQL, and two-simulator integration tests
with Docker running:

```powershell
.\mvnw.cmd verify
```

Run the standalone simulator suite:

```powershell
python -m pip install -r simulator/requirements.txt
python -m pytest -q simulator
```

On Linux/macOS, use `./mvnw verify` for Maven. The simulator tests are
sequential because simulator state is in memory. Integration tests use
Testcontainers and the restricted `payroute_app` role for application
requests.

Run the repository credential scan from Git Bash:

```bash
./scripts/scan-secrets.sh
```

It checks exact local-development placeholders against
[docs/secret-scan-allowlist.txt](docs/secret-scan-allowlist.txt), verifies
their permitted locations, and rejects other credential literals.

## OpenAPI

With the app running, export the generated OpenAPI document using the same
host port as `PAYROUTE_PORT`:

```powershell
$apiUrl = "http://localhost:$env:PAYROUTE_PORT"
curl.exe --fail "$apiUrl/v3/api-docs" --output docs/openapi.json
```

The committed export is [docs/openapi.json](docs/openapi.json). Swagger UI is
available at `/swagger-ui.html`.

## Design decisions

PayRoute keeps each PSP call outside database transactions, treats timeouts
and PSP 5xx responses as ambiguous, and fails over only when the first
provider definitely did not receive the authorization. The resolver checks
the original provider before any same-key replay. Unique constraints and
conditional updates prevent duplicate work. Money uses integer minor units,
and the ledger is append-only.

See [docs/design-decisions.md](docs/design-decisions.md) for alternatives,
trade-offs, operational consequences, and requirements for deferred features.

## Limitations

- Both providers are single-worker, in-memory simulators; their records and
  counters disappear on restart.
- The project uses synthetic data and is not connected to real payment
  networks.
- The resolver uses bounded status enquiries and same-key replays only after
  a definite not-found response. Unavailable status checks can leave a
  payment `UNKNOWN` until it reaches `MANUAL_REVIEW`.
- No refund API, settlement, fees, merchant notifications/outbox, or adaptive
  routing is implemented. `MANUAL_REVIEW` has no operator workflow yet.
- HS256 is used for local JWTs; production-grade asymmetric key management,
  key rotation, mTLS, IP allowlisting, and rate limiting are future work.
- Database-enforced state-transition legality is not implemented, and the
  `state_transition` table does not have TRUNCATE protection. Application
  checks remain the state-transition guard.
- The confirm timeout is a client-facing design budget, not an enforced
  server-side deadline. Only full capture is supported.

## Roadmap: Phases 5–8

| Phase | Proposed focus |
| --- | --- |
| 5 | **Built:** second provider, definite-failure authorization failover, per-provider circuit breakers, resolver, and PSP health endpoint. |
| 6 | **PLANNED:** refunds, transactional outbox notifications, and an operator review workflow. |
| 7 | **PLANNED:** routing evaluation, measured load tests, and operational hardening. |
| 8 | **PLANNED:** one advanced feature, selected after evaluation. |

The Phase 5 resolver and manual-review state are built; an operator review
queue is not. Planned features are not implemented. See
[docs/design-decisions.md](docs/design-decisions.md) for trade-offs.
