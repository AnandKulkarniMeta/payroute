# Phase 4 Webhook Demo

The demo exercises signed push delivery, asynchronous resolution of UNKNOWN
authorization and capture outcomes, duplicate and late-event safety, dropped
delivery behavior, invalid-signature rejection, and mismatch visibility.

## Requirements

- Docker Compose, Git Bash for Windows (or another Bash), Python 3, and curl.
- JDK 21 is not needed to run the demo; Compose builds and runs the app.
- Copy `.env.example` to `.env`. The sample webhook signing secret is
  intentionally insecure and must only be used for local development.
- The database volume is preserved. The script recreates the containers and
  adds uniquely keyed demo records; use a disposable development database if
  you do not want those rows in the local volume.
- The `.env.example` host API port is 8090. Set `PAYROUTE_PORT` to use another
  host port; webhook delivery always targets the app's internal port 8080.

## Run from Bash

```bash
PAYROUTE_PORT=8090 ./scripts/demo-phase4.sh
```

The output header names the detected Bash environment and the host API port.
Compose build, pull, and container-progress messages are suppressed; demo
steps and their `PASS`/`FAIL` results remain visible.

The simulator starts with `SIM_TEST_MODE=true` only while the demo runs, so it
can create the controlled mismatched event and sign an expired timestamp. The
script recreates the simulator with test mode disabled on exit, including
after a failed step.

## Checks

The script resets the simulator and explicitly posts every simulator
configuration used by a step. It prints a `PASS step N:` line for each of:

1. Normal push authorization/capture and admin event outcomes.
2. Authorization timeout-after-success resolved from UNKNOWN by a webhook.
3. Capture timeout-after-success resolved by a webhook, with one ledger entry,
   printed trial balance, and ledger-invariant checks.
4. Dropped authorization/capture webhooks, proving the PSP held a capture
   while PayRoute remains UNKNOWN; the output labels this as what the Phase 5
   resolver will fix.
5. Duplicate push deliveries, showing twice as many acknowledgements as unique
   events, one database event row per event, and one capture ledger entry.
6. A delayed informational pending event arriving after the result without
   changing payment state.
7. Tampered body, wrong secret, expired timestamp, and missing signature,
   each returning 401 without adding an application event row.
8. A correctly signed capture event with a mismatched amount, stored as
   `MISMATCH`, visible in the admin API, and leaving state unchanged.

Each failed check prints `FAIL` and exits non-zero. A successful run ends with
`All Phase 4 demo checks passed.` The real output from a successful run is
recorded in [demo-output-phase4.txt](./demo-output-phase4.txt).
