# PayRoute — Payment Orchestration Service

> **Honesty & Simulation Notice:** PayRoute is a portfolio-grade engineering project. **All Payment Service Providers (PSPs) are simulated by a dedicated PSP simulator built as part of this project; real PSPs and real payment networks are never called.** No benchmark claims are invented—all reported behaviour comes from tests run directly in this repository.

---

## Problem & Core Invariant

When a merchant platform orchestrates payments across multiple PSPs, a network timeout during an authorization or capture creates an **unknown outcome**: the PSP may have charged the customer before the response was lost, or it may have never received the request. Retrying blindly on another PSP risks double-charging; giving up blindly loses valid sales.

**PayRoute Core Invariant:**
> For any `payment_intent`, **at most one successful capture ever exists**.

Currently implemented: **Phase 1** (Modular monolith skeleton, PostgreSQL 16 Flyway schema & constraints, centralized `PaymentStateMachine`, idempotent intent creation, optimistic concurrency, dual JWT/API-key security, OpenAPI 3, Docker Compose, and Testcontainers integration suite).

---

## Architecture (Modular Monolith)

PayRoute uses a modular monolith (`com.payroute.*`) backed by a single PostgreSQL 16 database so intent state transitions, audit history, and (in upcoming phases) double-entry ledger entries and outbox events commit in a single ACID transaction:

- `api` — REST controllers, RFC 9457 `application/problem+json` error handling, dual auth (`JWT` + `X-API-Key`), OpenAPI 3
- `intent` — `PaymentIntent` lifecycle, centralized `PaymentStateMachine`, idempotency service, optimistic locking (`@Version`)
- `common` — Canonical `RequestHasher` (SHA-256), `CorrelationIdFilter` (`X-Correlation-ID` MDC), typed problem exceptions
- `routing`, `psp`, `webhook`, `ledger`, `outbox`, `resolver`, `admin` — Package boundaries prepared for Phases 2–8

See [docs/design-document.md](docs/design-document.md) and [docs/design-decisions.md](docs/design-decisions.md) for architecture diagrams, state machine transitions, and trade-offs.

---

## Tech Stack (Phase 1)

- **Java 21** (enforced via `maven-enforcer-plugin` `[21, 22)`) & **Maven Wrapper (`mvnw`)**
- **Spring Boot 3.4.5** (Web, Data JPA, JDBC, Security, Validation, Actuator)
- **PostgreSQL 16** & **Flyway** (`db/migration` for schema; `db/dev` loaded only under `dev`/`local` profiles)
- **JJWT 0.12.6** (HS256 JWT) + **SHA-256 API key auth**
- **Springdoc OpenAPI 2.8.6** (`/swagger-ui.html`, `/v3/api-docs`)
- **JUnit 5**, **AssertJ**, **jqwik**, **Testcontainers (PostgreSQL 16)**

---

## Setup & Running Locally

### Prerequisites
- **JDK 21** (`JAVA_HOME` pointing to Eclipse Temurin 21)
- **Docker** (for `docker compose` and Testcontainers integration tests)

### 1. Run with Docker Compose (App + PostgreSQL)

```bash
cp .env.example .env
docker compose up --build
```

The API starts on `http://localhost:8080`:
- Health: `http://localhost:8080/actuator/health`
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`

### 2. Run All Tests (Enforcer + Unit + Testcontainers PostgreSQL)

Windows PowerShell:
```powershell
.\mvnw.cmd verify
```

Linux / macOS:
```bash
./mvnw verify
```

---

## Security & Dev Credentials Warning

### Dual Authentication Rules
- **`X-API-Key`** (for `MERCHANT`): looked up via unique index on SHA-256 hash (`merchant.api_key_hash`) and compared in constant time. Raw API keys are never logged.
- **`Authorization: Bearer <jwt>`** (for `MERCHANT`, `OPS`, `FINANCE`, `ADMIN`): HS256 JWT signed with `PAYROUTE_JWT_SECRET`.
- Sending **both** `Authorization` and `X-API-Key` headers simultaneously is rejected with HTTP `400` (`conflicting_auth_headers`).
- Non-`ACTIVE` (`SUSPENDED`) merchants are rejected under both authentication methods.
- `MERCHANT` callers are strictly scoped to their authenticated `merchantId`; cross-merchant `GET` requests return `404`.

> **INSECURE DEV SEED WARNING:** When running with `SPRING_PROFILES_ACTIVE=dev`, Flyway loads `src/main/resources/db/dev/V1000__seed_dev_data.sql`, which seeds a **dev-only, insecure** merchant (`11111111-1111-1111-1111-111111111111`) with API key `pr_dev_insecure_merchant_key_do_not_use_in_prod`. **Never use this key or `dev` profile in production.** Both `prod` and `test` profiles strictly exclude `classpath:db/dev`.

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

## Known Limitations (Phase 1)
- PSP adapters, simulator, confirm/capture orchestration, double-entry ledger, webhooks, refunds, outbox, and unknown-outcome resolver are scheduled for Phases 2–8 and not yet implemented.
- All monetary amounts assume single-currency minor units (`BIGINT`) with no FX conversion.
- HS256 JWT uses a static env secret instead of asymmetric JWKS + rotation.
