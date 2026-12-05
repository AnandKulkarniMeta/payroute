# PayRoute — Payment Orchestration Service

> **Honesty & Simulation Notice:** PayRoute is a portfolio-grade engineering project. **All Payment Service Providers (PSPs) are simulated by a dedicated PSP simulator built as part of this project; real PSPs and real payment networks are never called.** No benchmark claims are invented—all reported behaviour comes from tests run directly in this repository.

---

## Problem & Core Invariant

When a merchant platform orchestrates payments across multiple PSPs, a network timeout during an authorization or capture creates an **unknown outcome**: the PSP may have charged the customer before the response was lost, or it may have never received the request. Retrying blindly on another PSP risks double-charging; giving up blindly loses valid sales.

**PayRoute Core Invariant:**
> For any `payment_intent`, **at most one successful capture ever exists**.

Phase 2 additionally enforces **at most one PSP authorization attempt per intent**: it records a pending attempt before sending and never retries an ambiguous result.

---

## Architecture (Modular Monolith)

PayRoute uses a modular monolith (`com.payroute.*`) backed by a single PostgreSQL 16 database so capture state transitions, audit history, and double-entry ledger entries commit in a single ACID transaction:

- `api` — REST controllers, RFC 9457 `application/problem+json` error handling, dual auth (`JWT` + `X-API-Key`), OpenAPI 3
- `intent` — `PaymentIntent` lifecycle, two-transaction authorization and capture flows, centralized `PaymentStateMachine`, idempotency service, optimistic locking (`@Version`)
- `ledger` — append-only double-entry capture ledger, reversals, balance view
- `common` — Canonical `RequestHasher` (SHA-256), `CorrelationIdFilter` (`X-Correlation-ID` MDC), typed problem exceptions
- `routing` — Deterministic active-rule matching and first-PSP selection
- `psp` — SimPSP adapter and centralized response/exception classification
- `webhook` — signed SimPSP webhook verification, event processing, and duplicate/order safety
- `admin` — read-only operational views, including paginated webhook-event history
- `outbox`, `resolver` — package boundaries reserved for later phases

See [docs/design-document.md](docs/design-document.md) and [docs/design-decisions.md](docs/design-decisions.md) for architecture diagrams, state machine transitions, and trade-offs.

---

## Tech Stack

- **Java 21** (enforced via `maven-enforcer-plugin` `[21, 22)`) & **Maven Wrapper (`mvnw`)**
- **Spring Boot 3.4.5** (Web, Data JPA, JDBC, Security, Validation, Actuator)
- **PostgreSQL 16** & **Flyway** (`db/migration` for schema; `db/dev` loaded only under `dev`/`local` profiles)
- **Python 3.12**, **FastAPI**, and **Uvicorn** for the single-worker in-memory simulator
- **JJWT 0.12.6** (HS256 JWT) + **SHA-256 API key auth**
- **Springdoc OpenAPI 2.8.6** (`/swagger-ui.html`, `/v3/api-docs`)
- **JUnit 5**, **AssertJ**, **jqwik**, **Testcontainers (PostgreSQL 16 and the simulator image)**, **pytest**

---

## Setup & Running Locally

### Prerequisites
- **JDK 21** (`JAVA_HOME` pointing to Eclipse Temurin 21)
- **Docker** (for `docker compose` and Testcontainers integration tests)

### 1. Run the stack with Docker Compose

```bash
cp .env.example .env
docker compose up --build
```

Compose starts PayRoute, PostgreSQL, and the simulator. The API starts on `http://localhost:8080`:
- Health: `http://localhost:8080/actuator/health`
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`
- Simulator health: `http://localhost:8000/health`
- Simulator config/stats: `http://localhost:8000/sim/config` and `http://localhost:8000/sim/stats`

Set `PAYROUTE_PORT` in `.env` to change the host port (for example, `8082`
when `8080` is already occupied). Compose provisions `payroute_app` on a new
database volume; Flyway uses the separate database-owner credentials.

If reusing a database volume created before the app role was added, start the
PostgreSQL service, wait for it to become healthy, then provision the role once:

```powershell
docker compose up -d postgres
docker compose exec -T postgres sh /docker-entrypoint-initdb.d/01-create-app-role.sh
```

PayRoute then applies the additive V7 grants during startup. This procedure
preserves the existing database volume and its data.

The simulator stores idempotency records and counters in memory, so it runs with **exactly one Uvicorn worker**. Restarting it clears its state.

The app's default confirm budget is 5 seconds. Its default PSP connect timeout (1 second), read timeout (3 seconds), and 500 ms safety margin must fit within that budget. This is a documented client timeout budget, not an enforced server-side cutoff; clients should set their own request timeout above it.

### 2. Confirm a payment intent

Create an intent as shown below, then confirm it using the returned intent ID:

```bash
curl -i -X POST http://localhost:8080/v1/payment-intents/INTENT_ID/confirm \
  -H "X-API-Key: pr_dev_insecure_merchant_key_do_not_use_in_prod"
```

The confirm endpoint does not need an `Idempotency-Key`: the intent's state and the unique pending-attempt index are the idempotency anchor. For an `UNKNOWN` (`202`) result, do not create another intent for the same order; the PSP may have authorized it.

| Result | HTTP | Meaning |
| --- | ---: | --- |
| `AUTHORISED` | 200 | Simulator approved; one authorization is recorded. |
| `FAILED` | 200 | Definite decline/rejection, or no route; inspect `failureCode` and `attempts`. |
| `UNKNOWN` | 202 | Outcome is ambiguous; no new authorization attempt will be made by another confirm. |
| Already `ROUTED` / `AUTH_PENDING` | 409 | `confirm_in_progress`; poll the intent state. |
| Other non-confirmable state | 409 | `invalid_state`. |

### 3. Capture a payment

After authorization succeeds, capture the **full authorized amount** using the same PSP. The endpoint accepts no body or client idempotency header; PayRoute records a deterministic operation key before making the PSP call:

```bash
curl -i -X POST http://localhost:8080/v1/payment-intents/INTENT_ID/capture \
  -H "X-API-Key: pr_dev_insecure_merchant_key_do_not_use_in_prod"
```

| Result | HTTP | Meaning |
| --- | ---: | --- |
| `CAPTURED` | 200 | PSP capture, payment state, attempt, audit transition, and balanced ledger entry committed together. |
| `AUTHORISED` | 200 | A definite capture decline/rejection; the authorization remains available for an explicit retry. |
| `UNKNOWN` | 202 | Outcome is ambiguous; PayRoute does not retry the capture. |
| Already `CAPTURE_PENDING` | 409 | `capture_in_progress`; poll the payment intent. |
| Other non-capturable state | 409 | `invalid_state`. |

### 4. Simulator configuration reference

`POST /sim/config` replaces the complete configuration. Probabilities must total `1.0` within `1e-9`; invalid configurations return 422. `GET /sim/config` returns the current values.

| Field | Type | Default | Meaning |
| --- | --- | ---: | --- |
| `seed` | integer | `1` | Seed for deterministic outcome, latency, decline-code, and status-enquiry choices. |
| `approve_probability` | number | `0.80` | Probability of an approval. |
| `decline_probability` | number | `0.10` | Probability of a definite decline. |
| `timeout_before_processing_probability` | number | `0.02` | Timeout response without creating an authorization. |
| `timeout_after_success_probability` | number | `0.02` | Create the authorization, then delay and return a timeout. |
| `five_xx_before_processing_probability` | number | `0.03` | Return 503 without creating an authorization. |
| `five_xx_after_success_probability` | number | `0.03` | Create the authorization, then return 502. |
| `latency_mu` | number | `4.0` | Log-normal latency location parameter in log milliseconds. |
| `latency_sigma` | number | `0.25` | Log-normal latency scale parameter. |
| `fixed_latency_ms` | integer or `null` | `null` | Override the generated latency; intended for tests. |
| `timeout_delay_ms` | integer | `3000` | Delay before timeout scenarios return. |
| `forced_scenario` | string or `null` | `null` | Force one of `approve`, `decline`, `timeout_before_processing`, `timeout_after_success`, `5xx_before_processing`, or `5xx_after_success`. |
| `status_enquiry_failure_rate` | number | `0.0` | Deterministic probability of a 503 from the status-enquiry endpoint. |
| `capture_outcomes.capture_success` | number | `1.0` | Capture succeeds and is held by the simulator. |
| `capture_outcomes.capture_declined` | number | `0.0` | Capture is definitively declined. |
| `capture_outcomes.timeout_before_processing` | number | `0.0` | Return 504 without creating a capture. |
| `capture_outcomes.timeout_after_success` | number | `0.0` | Create the capture, then return 504. |
| `capture_outcomes.5xx_before_processing` | number | `0.0` | Return 503 without creating a capture. |
| `capture_outcomes.5xx_after_success` | number | `0.0` | Create the capture, then return 502. |
| `forced_capture_scenario` | string or `null` | `null` | Force one capture outcome for each new capture key; valid values are the six `capture_outcomes` keys. |

The `X-Sim-Scenario` header is accepted only when the simulator starts with `SIM_TEST_MODE=true`; Compose runs it with test mode disabled. The header is for direct simulator tests, not forwarded by PayRoute.

#### Webhook configuration and API

The simulator configuration includes this nested `webhooks` object. `POST
/sim/config` replaces the complete config, so include the full returned
configuration, including this object, when updating it. Compose supplies the
development secret and target URL from
`SIM_WEBHOOK_SECRET` and `SIM_WEBHOOK_TARGET_URL`; webhook delivery remains
disabled until `enabled` is set to `true`.

```json
{
  "webhooks": {
    "enabled": false,
    "target_url": "http://app:8080/v1/webhooks/simpsp",
    "secret": "dev-only-insecure-sim-webhook-secret-change-in-production-32bytes!",
    "delivery_mode": "hold",
    "pending_events_enabled": false,
    "pending_delay_ms": 0,
    "result_delay_ms": 0,
    "jitter_ms": 0,
    "duplicate_probability": 0.0,
    "duplicate_delay_ms": 0,
    "drop_probability": 0.0,
    "max_delivery_attempts": 3,
    "retry_backoff_ms": 100
  }
}
```

`delivery_mode` is `hold` or `push`; push mode requires an absolute HTTP(S)
`target_url`. The secret must be at least 32 characters. The example secret is
insecure and for local development only. Delay and probability controls
deterministically model pending/result ordering, jitter, duplicate deliveries,
and dropped deliveries.

Created events have this schema (capture events identify their original
authorization; `capture_id` and `decline_code` may be `null`):

```json
{
  "event_id": "evt_<24 lowercase hex characters>",
  "type": "authorization.approved",
  "created_at": "2026-01-01T12:00:00Z",
  "data": {
    "idempotency_key": "payroute-intent-auth-...",
    "reference": "payment-intent-uuid",
    "authorization_id": "auth_...",
    "capture_id": null,
    "amount_minor": 1200,
    "currency": "INR",
    "decline_code": null
  }
}
```

Deliveries are signed over the exact UTF-8 body bytes using
`X-Sim-Signature: t=<unix_seconds>,v1=<hex>`. Use
`GET /sim/webhooks/events` to inspect event delivery status and
`GET /sim/webhooks/events/{event_id}/delivery` to retrieve a hold-mode
delivery's headers and body. `POST /sim/webhooks/emit` is test-mode-only.
`/sim/stats` adds `webhook_events_created`, `deliveries_attempted`,
`deliveries_acked`, `deliveries_failed`, and `deliveries_dropped`.

PayRoute accepts signed notifications at `POST /v1/webhooks/simpsp` and
exposes a read-only, OPS/ADMIN-only event history at
`GET /v1/admin/webhook-events`. The API returns event outcomes such as
`APPLIED`, `ALREADY_APPLIED`, `IGNORED_INFORMATIONAL`, `UNMATCHED`,
`MISMATCH`, and `CONFLICT`; duplicate deliveries return `DUPLICATE` without
creating another stored event.

#### Capture simulator API

```http
POST /v1/authorizations/{authorization_id}/capture
Idempotency-Key: payroute-intent-capture-1
Content-Type: application/json

{"amount_minor": 1200}
```

Only the full authorized amount is accepted. A successful response is
`{"id":"...","authorization_id":"...","status":"captured","decline_code":null}`;
a definite decline has `status:"declined"` and a `decline_code` of
`authorization_expired` or `capture_not_allowed`. Unknown authorization IDs
return 404, non-approved authorizations and already-captured authorizations
return 409 (`not_capturable` and `already_captured` respectively), and a
different amount returns 422.

Capture outcomes are deterministic from the configured seed and idempotency
key. `capture_outcomes` defaults to all-success and must sum to `1.0` within
`1e-9`. A same-key/same-body replay returns the stored result without another
capture or delay; a same-key/different-body request returns 422. For
`timeout_after_success` and `5xx_after_success`, the initial request returns
504 or 502 after the capture is held, while replay returns the stored captured
result. Before-processing outcomes hold no capture. The simulator still uses
the shared `fixed_latency_ms`, `latency_mu`, `latency_sigma`, and
`timeout_delay_ms` settings for capture requests.

`GET /v1/captures/by-key/{key}` returns the stored captured or declined result,
or 404 if no result exists; it can return 503 according to
`status_enquiry_failure_rate`. `/sim/stats` keeps the authorization keys
`authorisations_held`, `requests_received`, and `per_outcome`, and adds
`captures_held`, `duplicate_capture_attempts`, `capture_requests_received`,
and `capture_per_outcome`. `captures_held` counts successful captures only.
`POST /sim/reset` clears authorization and capture records, counters, and
configuration.

### 4. Run tests

The test suites run on the host with local JDK 21; Maven is not run inside Docker. Docker must be running for Testcontainers.

Windows PowerShell:

```powershell
python -m pip install -r simulator/requirements.txt
python -m pytest -q simulator
.\mvnw.cmd verify
```

Linux / macOS:

```bash
python -m pip install -r simulator/requirements.txt
python -m pytest -q simulator
./mvnw verify
```

The Maven verification runs the Java unit tests and PostgreSQL/simulator Testcontainers integration suites. Simulator configuration tests run sequentially because simulator state is in memory.

The separately invoked ledger performance experiment and its measured results
are documented in [docs/performance-run.md](docs/performance-run.md).

---

## Demo

The Phase 4 webhook demo recreates the Compose containers, preserves the PostgreSQL
volume, resets and explicitly configures the simulator, then checks capture,
signed push delivery, asynchronous UNKNOWN resolution, duplicate and late
delivery handling, rejected attacks, mismatch visibility, and ledger
invariants. It enables simulator test mode only for the run and recreates the
simulator with test mode disabled on exit.

From Git Bash, WSL, or another Bash:

```bash
PAYROUTE_PORT=8082 ./scripts/demo-phase4.sh
```

The Phase 4 demo preserves the database volume and uses unique demo records.
Full instructions and a captured successful run are in
[docs/demo-phase4.md](docs/demo-phase4.md) and
[docs/demo-output-phase4.txt](docs/demo-output-phase4.txt).

The earlier Phase 3 ledger and database-protection demo remains available as
`scripts/demo-phase3.sh`. Both demos preserve the PostgreSQL volume unless you
run `docker compose down -v` first to remove it and start with a fresh local
database.

From Git Bash, WSL, or another Bash, run the Phase 3 demo with:

```bash
PAYROUTE_PORT=8082 ./scripts/demo-phase3.sh
```

From Windows PowerShell (requires Git for Windows Bash):

```powershell
$env:PAYROUTE_PORT = "8082" # Omit when the API is reachable on port 8080.
.\scripts\demo.ps1
```

`demo.ps1` invokes `demo-phase3.sh`, so both entry points run the same checks.
The demo prints `PASS step 1:` through `PASS step 9:` and ends with
`All Phase 3 demo checks passed.` Any mismatch prints `FAIL` and exits
non-zero. It uses the insecure dev seed unless `PAYROUTE_API_KEY` is set; never
use the development key outside local development. Full instructions and a
captured successful run are in [docs/demo-phase3.md](docs/demo-phase3.md) and
[docs/demo-output-phase3.txt](docs/demo-output-phase3.txt).

The separate 300,000-posting scale experiment and measured run are documented
in [docs/performance-run.md](docs/performance-run.md).

## Security & Dev Credentials Warning

### Dual Authentication Rules
- **`X-API-Key`** (for `MERCHANT`): looked up via unique index on SHA-256 hash (`merchant.api_key_hash`) and compared in constant time. Raw API keys are never logged.
- **`Authorization: Bearer <jwt>`** (for `MERCHANT`, `OPS`, `FINANCE`, `ADMIN`): HS256 JWT signed with `PAYROUTE_JWT_SECRET`.
- Sending **both** `Authorization` and `X-API-Key` headers simultaneously is rejected with HTTP `400` (`conflicting_auth_headers`).
- Non-`ACTIVE` (`SUSPENDED` or `ARCHIVED`) merchants are rejected under both authentication methods.
- `MERCHANT` callers are strictly scoped to their authenticated `merchantId`; cross-merchant `GET` requests return `404`.

> **INSECURE DEV SEED WARNING:** When running with `SPRING_PROFILES_ACTIVE=dev`, Flyway loads `src/main/resources/db/dev/V1000__seed_dev_data.sql`, which seeds a **dev-only, insecure** merchant (`11111111-1111-1111-1111-111111111111`) with API key `pr_dev_insecure_merchant_key_do_not_use_in_prod`. **Never use this key or `dev` profile in production.** Both `prod` and `test` profiles strictly exclude `classpath:db/dev`. The `dev` profile also allows out-of-order migrations so schema upgrades can run after a database has applied the higher-version `V1000` seed.

> **Production JWT Note:** This build reads an HS256 symmetric secret from `PAYROUTE_JWT_SECRET` for local simplicity. Production deployments must use asymmetric signing keys (`RS256` or `EdDSA` via JWKS) with automated key rotation.

### Example Request (`dev` profile)

```bash
curl -i -X POST http://localhost:8080/v1/payment-intents \
  -H "Content-Type: application/json" \
  -H "X-API-Key: pr_dev_insecure_merchant_key_do_not_use_in_prod" \
  -H "Idempotency-Key: order-1001" \
  -d '{"amountMinor": 25000, "currency": "INR", "paymentMethod": "UPI", "bankCode": "HDFC"}'
```

---

## Known Limitations
- The simulator is in-memory and single-process; restarting it loses its idempotency records and stats.
- A process crash after recording an attempt but before committing the PSP result leaves the intent `AUTH_PENDING` with a `PENDING` attempt. Re-confirms return `409`; the Phase 5 resolver is needed to resolve this safely.
- A process crash after recording a capture attempt leaves the intent `CAPTURE_PENDING` with a `PENDING` attempt. Re-captures return `409`; an ambiguous PSP outcome also returns `202`. The unknown-outcome resolver is not implemented yet.
- Database-level state-transition legality and TRUNCATE protection for `state_transition` are deferred; those protections currently rely on application checks and the existing row-mutation trigger.
- The unknown-outcome resolver, status-enquiry polling, refunds, settlement, fees, outbox notifications, circuit breakers, retry/failover, and adaptive routing are deferred.
- The confirm deadline is a merchant-facing design budget, not a server-enforced request cutoff.
- All monetary amounts assume single-currency minor units (`BIGINT`) with no FX conversion.
- HS256 JWT uses a static env secret instead of asymmetric JWKS + rotation.
