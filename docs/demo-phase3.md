# Phase 3 Demo

The demo exercises a captured payment, ledger balances and database protections,
then demonstrates the ambiguous-capture case where the simulator captured the
payment but PayRoute did not receive a definite response.

## Requirements

- Docker Compose, Git for Windows Bash (or another Bash), Python 3, and curl.
- The project database owner and `payroute_app` credentials configured as in
  `.env.example`.
- The example host port is 8090; set `PAYROUTE_PORT` to another free port if needed.

The scripts stop and recreate the Compose containers, then run `docker compose
up --build -d`. They preserve the named PostgreSQL volume and its data, reset
the simulator, and set the complete simulator config explicitly before each
step. Use a disposable development database if you do not want demo ledger
rows added to the existing volume.

## Run from Bash

```bash
PAYROUTE_PORT=8090 ./scripts/demo-phase3.sh
```

## Run from PowerShell

`demo.ps1` launches the same Bash script and therefore uses exactly the same
steps and assertions:

```powershell
$env:PAYROUTE_PORT = "8082"
.\scripts\demo.ps1
```

The API key defaults to the insecure local dev seed. Set `PAYROUTE_API_KEY` to
override it. Never use the development key outside a local development setup.

## Checks

The script prints one `PASS step N:` line for each of these checks:

1. Recreate the stack, wait for app/simulator health, reset simulator state, and
   set explicit authorization/capture scenarios.
2. Create an intent, confirm it, and capture it.
3. Verify exactly one capture entry and the expected 1,200-minor-unit debit and
   credit posting lines.
4. Print the trial balance and validate complete sequential posting lines and
   equal debit/credit totals.
5. Verify the restricted `payroute_app` role is denied UPDATE, DELETE, and
   TRUNCATE.
6. Verify owner-level append-only triggers and print each PostgreSQL error.
   Single-table `TRUNCATE account` and `TRUNCATE ledger_entry` are reported as
   PostgreSQL's native foreign-key refusal, not as trigger failures.
7. Prove an unbalanced ledger entry is rejected at transaction COMMIT and
   rolled back.
8. Force a PSP capture success with a lost response; verify HTTP 202/UNKNOWN,
   no capture ledger entry, and an increment in simulator `captures_held`.
   The script identifies this as “what the Phase 5 resolver will fix.”
9. Recheck final payment states and ledger invariants, then print the final
   trial balance.

Any failed assertion prints `FAIL` and exits non-zero. A successful run ends
with `All Phase 3 demo checks passed.` Its exact output is saved in
`docs/demo-output-phase3.txt` after a successful run.
