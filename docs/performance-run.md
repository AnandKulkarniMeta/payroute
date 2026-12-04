# Ledger Performance Run

Run the large experiment separately from routine verification:

```powershell
.\mvnw.cmd -Dtest=LedgerPerformanceRun test
```

The Testcontainers experiment uses PostgreSQL 16 Alpine and the restricted
`payroute_app` role. It inserts 150,000 payment intents and ledger entries plus
300,000 balanced posting rows in one transaction. It asserts the posting count
and derived balance, counts triggers on `account`, `ledger_entry`, and `posting`,
and verifies that none are disabled. The test completed with **1 test passed,
0 failures, 0 errors, 0 skipped**.

## Observed Result

On the Windows/Docker environment used for this run:

- Insert transaction: **95,422 ms**
- Entries and postings: **150,000** and **300,000**
- Ledger/account triggers: **10 enabled, 0 disabled**
- Account-balance query: **35.553 ms** execution, **0.192 ms** planning
- Ledger-entry detail query: **25.662 ms** execution, **0.256 ms** planning

The account-balance plan used an account primary-key index scan and a bitmap
index/heap scan of `posting` through `idx_posting_account` (1,975 shared buffer
hits). The detail plan used `idx_ledger_entry_intent`, a parallel sequential
scan of `posting`, and a sequential scan of `account` (3,789 shared hits and 4
reads).

Host CPU and memory were not recorded. Treat these as local smoke-test results,
not throughput claims or service-level guarantees.
