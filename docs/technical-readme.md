# PayRoute MVP

> Run the commands in this guide from the repository root unless noted.

PayRoute is a payment-orchestration teaching project. It accepts a merchant
payment request, records each operation before contacting a provider, and
avoids retrying an ambiguous request where doing so could charge a customer
twice. The MVP covers Phases 1–4: payment intents, one simulated provider,
full capture, a double-entry ledger, and signed webhooks that can resolve
some `UNKNOWN` outcomes.

**No real payment network or PSP is called.** SimPSP is an in-memory simulator
with synthetic data; this is not production payment software.

## Architecture

```mermaid
flowchart LR
    M[Merchant] -->|REST and API key| API[PayRoute API and authentication]
    OPS[Operations] -->|JWT| Admin[Admin read API]
    API --> Intent[Intent and state machine]
    Intent --> Routing[Deterministic routing]
    Intent --> Adapter[SimPSP adapter]
    Adapter -->|HTTP| Sim[SimPSP simulator]
    Sim -->|Signed webhook POST| Hook[Webhook endpoint and signature verifier]
    Hook --> Processor[Webhook decision and transaction processor]
    Processor --> Intent
    Intent --> DB[(PostgreSQL 16)]
    Processor --> DB
    Ledger[Append-only capture ledger] --> DB
    Admin --> DB
```

The Java/Spring application is a modular monolith. PostgreSQL is the shared
transaction boundary for intent state, attempts, audit transitions, webhook
events, and ledger postings. The app uses the restricted `payroute_app` role;
Flyway uses the database owner. The Python/FastAPI simulator runs as one
Uvicorn worker and keeps its records and counters in memory.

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

1. Copy the local development settings from [`.env.example`](../.env.example):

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
operation.

## API reference

| Method and path | Access | Purpose and typical response |
| --- | --- | --- |
| `POST /v1/payment-intents` | `MERCHANT` | Create or replay an intent; requires `Idempotency-Key`; returns `201`. |
| `GET /v1/payment-intents/{id}` | `MERCHANT`, `OPS`, `FINANCE`, `ADMIN` | Read state and transition history; merchants are scoped to their own merchant ID. |
| `POST /v1/payment-intents/{id}/confirm` | `MERCHANT` | Request authorization; `200` for definite result, `202` for `UNKNOWN`, `409` for in-progress/invalid state. |
| `POST /v1/payment-intents/{id}/capture` | `MERCHANT` | Capture the full authorized amount; `200` for definite result, `202` for `UNKNOWN`, `409` for in-progress/invalid state. |
| `POST /v1/webhooks/{psp}` | SimPSP HMAC signature | Accept signed provider events; only the SimPSP path is supported. Invalid signature `401`, malformed payload `400`, duplicate/processed event `200`. |
| `GET /v1/admin/webhook-events` | `OPS`, `ADMIN` | Newest-first, paginated event history; filters: `outcome`, `intentId`, `from`, `to`, `page`, `size` (1–100). |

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
| `SIMULATOR_PORT` | `8000` | Host port mapped to simulator port `8000`. |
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
| `SIM_WEBHOOK_SECRET` | insecure dev placeholder | Shared by the simulator signer and PayRoute verifier; at least 32 characters. |
| `SIM_WEBHOOK_TARGET_URL` | `http://app:8080/v1/webhooks/simpsp` | Simulator's container-to-container push target; do not use the host port. |
| `PAYROUTE_SIMPSP_WEBHOOK_TOLERANCE` | `300s` | Accepted signature timestamp window. |
| `PAYROUTE_SIMPSP_WEBHOOK_MAX_BODY_SIZE` | `65536` | Maximum webhook body size in bytes. |
| `SERVER_PORT` | Fixed to `8080` in Compose | Container-side app port; `PAYROUTE_PORT` changes only the host mapping. |

Webhook config in the simulator also includes `enabled`, `delivery_mode`
(`hold` or `push`), `pending_events_enabled`, pending/result delays, jitter,
duplicate/drop probabilities, retry count, and retry backoff. The secret
configured in the simulator must match `SIM_WEBHOOK_SECRET`; do not commit a
real secret. See the simulator config section in
[demo-phase4.md](demo-phase4.md) for a complete request shape.

## Demos

The Phase 3 demo checks capture accounting, ledger balance, database role
restrictions, append-only protections, and an ambiguous capture. The Phase 4
demo exercises signed webhook recovery, duplicates, late informational
events, dropped deliveries, rejected signatures, mismatch visibility, and
ledger invariants. Each script checks its own results and exits non-zero on
failure.

Scripts: [Phase 3 Bash](../scripts/demo-phase3.sh),
[Phase 4 Bash](../scripts/demo-phase4.sh), [Phase 3 PowerShell](../scripts/demo.ps1),
and [Phase 4 PowerShell](../scripts/demo-phase4.ps1).

Git Bash or WSL:

```bash
PAYROUTE_PORT=8090 ./scripts/demo-phase3.sh
PAYROUTE_PORT=8090 ./scripts/demo-phase4.sh
```

Windows PowerShell launchers (Git for Windows required):

```powershell
$env:PAYROUTE_PORT = '8090'
.\scripts\demo.ps1
.\scripts\demo-phase4.ps1
```

Both demos preserve the named PostgreSQL volume unless you remove it first.
The Phase 4 script temporarily enables test-only simulator controls and
recreates the simulator with those controls disabled on exit. The successful
Phase 4 run is recorded in [demo-output-phase4.txt](demo-output-phase4.txt);
step-by-step details are in [demo-phase4.md](demo-phase4.md). The
Phase 3 walkthrough is in [demo-phase3.md](demo-phase3.md).

## Tests and checks

Run all Java unit, property, PostgreSQL, and simulator-container integration
tests with Docker running:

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
[secret-scan-allowlist.txt](secret-scan-allowlist.txt), verifies
their permitted locations, and rejects other credential literals.

## OpenAPI

With the app running, export the generated OpenAPI document using the same
host port as `PAYROUTE_PORT`:

```powershell
$apiUrl = "http://localhost:$env:PAYROUTE_PORT"
curl.exe --fail "$apiUrl/v3/api-docs" --output docs/openapi.json
```

The committed export is [openapi.json](openapi.json). Swagger UI is
available at `/swagger-ui.html`.

## Design decisions

PayRoute keeps each PSP call outside database transactions, treats timeouts
and PSP 5xx responses as ambiguous, and uses unique constraints plus
conditional updates to prevent duplicate work. Only verified webhooks are
stored; event, state, transition, and capture-ledger effects commit together.
Money is stored in integer minor units, and the ledger is append-only.

See [design-decisions.md](design-decisions.md) for alternatives,
trade-offs, operational consequences, and requirements for deferred features.

## Limitations

- SimPSP is the only provider and is a single-worker, in-memory simulator;
  its records and counters disappear on restart.
- The project uses synthetic data and is not connected to real payment
  networks.
- There is no unknown-outcome resolver or status-enquiry polling yet. A
  process crash can leave a pending attempt that requires future recovery.
- No automatic failover, circuit breaker, refund API, settlement, fees,
  merchant notifications, or adaptive routing is implemented.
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
| 5 | Recover pending and `UNKNOWN` operations with bounded provider status enquiries, idempotent reconciliation, and audit history. |
| 6 | Add operator review workflows and reliable merchant-facing notifications through a transactional outbox and replayable delivery process. |
| 7 | Add a second provider and carefully constrained resilience/security controls: failover only on definite failures, circuit breaking, rate limits, IP policy, mTLS, and audited signing-key rotation. |
| 8 | Evaluate adaptive/ML routing only after collecting representative data, with offline evaluation, explainability, safety limits, and a deterministic fallback. |

These are future requirements, not implemented features. Refunds and dead-letter
handling also require explicit domain, ledger, retry, and operational designs;
see the deferred-work section in
[design-decisions.md](design-decisions.md).
