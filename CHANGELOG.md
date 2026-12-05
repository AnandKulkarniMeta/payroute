# Changelog

## 0.1.0-mvp — Phases 1–4

- **Phase 1:** Added the payment-intent API, merchant authentication, PostgreSQL persistence, idempotent intent creation, and the SimPSP simulator.
- **Phase 2:** Added deterministic routing, authorization attempts, conservative handling of timeouts and PSP 5xx responses as `UNKNOWN`, and race-safe confirmation.
- **Phase 3:** Added atomic full capture, the append-only double-entry ledger, database role separation, and ledger-invariant demos.
- **Phase 4:** Added signed SimPSP webhooks, immutable event storage, duplicate and ordering safety, asynchronous resolution of UNKNOWN outcomes, admin event reads, and MVP demos.
