<h1 align="center">PayRoute</h1>

<p align="center">
  A safety layer between online shops and payment companies, designed so every
  rupee is charged once and written down correctly.<br>
  <a href="docs/technical-readme.md">For developers: technical README</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-007396?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring_Boot-Spring-6DB33F?style=flat-square" alt="Spring Boot">
  <img src="https://img.shields.io/badge/PostgreSQL-16-4169E1?style=flat-square" alt="PostgreSQL 16">
  <img src="https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square" alt="Docker Compose">
  <img src="https://img.shields.io/badge/version-v0.1.0--mvp-555?style=flat-square" alt="Version v0.1.0-mvp">
</p>

<p align="center">
  <img src="docs/assets/hero-flow.svg" alt="PayRoute asks a payment company to approve and collect, records matching ledger lines, and safely resolves a later signed result" width="800">
</p>

## The real-world problem

A customer pays, the connection drops, and nobody knows if the money moved.
Retrying can charge twice; marking it failed can lose a real sale.
The books must also balance.

<p align="center">
  <img src="docs/assets/problem.svg" alt="Three panels show a sent charge, a dropped connection, and the two bad guesses: charge twice or lose the sale" width="800">
</p>

## How PayRoute handles it

- Never guess: a silent result becomes `UNKNOWN`; PayRoute does not retry it.
- One attempt per payment: idempotency keys and database guards block duplicates.
- A verified, signed message from the payment company can settle an unknown result.
- The capture ledger is write-once, with equal debit and credit lines.
- Database guardrails backstop the code with uniqueness and balance constraints.

## How a payment flows today

<p align="center">
  <img src="docs/assets/payment-flow.svg" alt="Simplified Created, Authorised, Captured, Failed, and Unknown payment states with signed-webhook resolution" width="800">
</p>

Created moves through routing and approval to Authorised; capture has its own pending step.
A connection timeout is `UNKNOWN`, not proof of failure.
A matching signed webhook can later move it to the verified result.

## See it run

<p align="center">
  <img src="docs/assets/terminal-replay.svg" alt="Animated excerpt of the actual Phase 4 demo output, with skipped transcript lines marked by ellipses" width="800">
</p>

Full transcripts: [Phase 3](docs/demo-output-phase3.txt) · [Phase 4](docs/demo-output-phase4.txt).
Run both demos from Bash (Git Bash on Windows):

```bash
PAYROUTE_PORT=8090 ./scripts/demo-phase3.sh && PAYROUTE_PORT=8090 ./scripts/demo-phase4.sh
```

<!-- paste GitHub-uploaded demo video URL here -->

## Where the project is

| Phase | Status | What is included |
| --- | --- | --- |
| 1 | ✓ BUILT | Payment intents, authentication, and routing foundation |
| 2 | ✓ BUILT | Safe authorization with a simulated payment company |
| 3 | ✓ BUILT | Full capture and balanced, append-only ledger |
| 4 | ✓ BUILT | Signed webhooks and event history |
| 5 | PLANNED | Resolve unknown results with the original company |
| 6 | PLANNED | Second company, safe failover, and circuit breaker |
| 7 | PLANNED | Refunds, outbox notifications, and manual review |
| 8 | PLANNED | Routing evaluation, load tests, and one advanced feature |

<p align="center">
  <img src="docs/assets/roadmap-final.svg" alt="Planned Phases 5 to 8 design: safe provider failover, original-provider resolution, refunds, notifications, review, and a balanced ledger" width="800">
</p>

This is a design concept only; every item in the diagram is PLANNED, not built.

## Run it in 3 commands

In PowerShell, copy the example settings, start the services, then check health:

```powershell
Copy-Item .env.example .env
$env:PAYROUTE_PORT = '8090'; docker compose up --build --detach
curl.exe --fail http://localhost:8090/actuator/health
```

Port `8090` is the documented host default; the app stays on container port `8080`.
Change `PAYROUTE_PORT` and the health URL together if you choose another host port.
Git Bash on Windows is needed for the Bash demo commands above.

## What's inside

Java 21, Spring Boot, PostgreSQL, a Python payment-company simulator, and Docker Compose.
At `v0.1.0-mvp`: **137 Java tests** and **63 simulator tests** passed.
Read the [technical README](docs/technical-readme.md) and
[design decisions](docs/design-decisions.md); browse the
[OpenAPI document](docs/openapi.json), [Phase 3 demo guide](docs/demo-phase3.md),
and [Phase 4 demo guide](docs/demo-phase4.md).

## Honest limits

- The payment company is simulated; no real payment network is called.
- Data is synthetic, and simulator records are held in memory.
- No resolver yet: a lost message can leave a payment `UNKNOWN` (resolver: PLANNED).
- Example credentials are development-only; never use them in production.
