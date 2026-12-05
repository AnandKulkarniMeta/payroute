# Ledger Performance Run

Run this experiment separately from routine verification:

```powershell
.\mvnw.cmd -Dtest=LedgerPerformanceRun test
```

The Testcontainers experiment uses PostgreSQL 16 Alpine and the restricted
`payroute_app` role. It inserts 150,000 payment intents, 150,000 ledger entries,
and 300,000 balanced posting rows in one transaction. It asserts the posting
count and derived balance, counts triggers on `account`, `ledger_entry`, and
`posting`, and verifies that none are disabled.

## Recorded Run Facts

- Operating system: Microsoft Windows 11 Home Single Language, version
  `10.0.26300`, 64-bit.
- Computer model: Lenovo `82AU`.
- Processor: Intel Core i5-10300H CPU @ 2.50GHz; 4 cores, 8 logical processors.
- Installed physical memory reported by Windows: 17,041,244,160 bytes.
- Java: OpenJDK Temurin `21.0.13.1+2` (64-bit).
- Docker server: `29.6.2`, Linux `x86_64` engine.
- Insert transaction elapsed time reported by the harness: **108,081 ms**.
- Rows: **150,000 entries** and **300,000 postings**.
- Inspected ledger/account triggers: **10 enabled, 0 disabled**.
- Account-balance query: planning **0.289 ms**, execution **45.784 ms**.
- Ledger-entry detail query: planning **0.288 ms**, execution **48.399 ms**.
- Harness result: **1 test passed, 0 failures, 0 errors, 0 skipped**.

An earlier recorded run observed a 95,422 ms insert transaction, a 35.553 ms
balance query, and a 25.662 ms detail query. Those figures are only a prior
observation of run-to-run variation; they are not targets or acceptance
thresholds. The measurements above are the latest recorded run.

The complete EXPLAIN output printed by the successful test run is reproduced
below verbatim.

## Raw EXPLAIN Output

```text
PERF entries=150000 postings=300000 elapsed_ms=108081 triggers=10 disabled=0
EXPLAIN ANALYZE account_balance:
Subquery Scan on account_balance  (cost=20.77..2960.30 rows=1 width=32) (actual time=45.667..45.670 rows=1 loops=1)
  Buffers: shared hit=1975
  ->  GroupAggregate  (cost=20.77..2960.29 rows=1 width=192) (actual time=45.666..45.667 rows=1 loops=1)
        Buffers: shared hit=1975
        ->  Nested Loop Left Join  (cost=20.77..2952.39 rows=1574 width=112) (actual time=3.793..36.272 rows=150000 loops=1)
              Buffers: shared hit=1975
              ->  Index Scan using account_pkey on account  (cost=0.15..8.17 rows=1 width=96) (actual time=0.021..0.025 rows=1 loops=1)
                    Index Cond: (id = '1e64690d-c27a-4cca-9e28-a5a867bdcf65'::uuid)
                    Buffers: shared hit=2
              ->  Bitmap Heap Scan on posting  (cost=20.62..2928.49 rows=1574 width=32) (actual time=3.765..18.902 rows=150000 loops=1)
                    Recheck Cond: (account_id = '1e64690d-c27a-4cca-9e28-a5a867bdcf65'::uuid)
                    Heap Blocks: exact=1852
                    Buffers: shared hit=1973
                    ->  Bitmap Index Scan on idx_posting_account  (cost=0.00..20.23 rows=1574 width=0) (actual time=3.526..3.527 rows=150000 loops=1)
                          Index Cond: (account_id = '1e64690d-c27a-4cca-9e28-a5a867bdcf65'::uuid)
                          Buffers: shared hit=121
Planning:
  Buffers: shared hit=3
Planning Time: 0.289 ms
Execution Time: 45.784 ms
EXPLAIN ANALYZE ledger entry detail:
Gather Merge  (cost=8240.97..8393.81 rows=1310 width=52) (actual time=41.986..48.196 rows=2 loops=1)
  Workers Planned: 2
  Workers Launched: 2
  Buffers: shared hit=3789 read=4
  ->  Sort  (cost=7240.94..7242.58 rows=655 width=52) (actual time=33.955..33.970 rows=1 loops=3)
        Sort Key: posting.line_no
        Sort Method: quicksort  Memory: 25kB
        Buffers: shared hit=3789 read=4
        Worker 0:  Sort Method: quicksort  Memory: 25kB
        Worker 1:  Sort Method: quicksort  Memory: 25kB
        ->  Hash Join  (cost=1848.38..7210.31 rows=655 width=52) (actual time=24.528..33.898 rows=1 loops=3)
              Hash Cond: (posting.account_id = account.id)
              Buffers: shared hit=3775 read=4
              ->  Hash Join  (cost=1827.35..7187.55 rows=655 width=36) (actual time=24.305..33.672 rows=1 loops=3)
                    Hash Cond: (posting.entry_id = ledger_entry.id)
                    Buffers: shared hit=3714 read=4
                    ->  Parallel Seq Scan on posting  (cost=0.00..5015.83 rows=131183 width=52) (actual time=0.011..19.043 rows=100000 loops=3)
                          Buffers: shared hit=3704
                    ->  Hash  (cost=1818.74..1818.74 rows=689 width=16) (actual time=0.119..0.121 rows=1 loops=3)
                          Buckets: 1024  Batches: 1  Memory Usage: 9kB
                          Buffers: shared hit=10 read=4
                          ->  Bitmap Heap Scan on ledger_entry  (cost=21.76..1818.74 rows=689 width=16) (actual time=0.108..0.110 rows=1 loops=3)
                                Recheck Cond: (intent_id = '000100fa-2452-4878-9424-fc29caf6b61e'::uuid)
                                Heap Blocks: exact=1
                                Buffers: shared hit=10 read=4
                                ->  Bitmap Index Scan on idx_ledger_entry_intent  (cost=0.00..21.59 rows=689 width=0) (actual time=0.088..0.088 rows=1 loops=3)
                                      Index Cond: (intent_id = '000100fa-2452-4878-9424-fc29caf6b61e'::uuid)
                                      Buffers: shared hit=7 read=4
              ->  Hash  (cost=14.90..14.90 rows=490 width=48) (actual time=0.033..0.034 rows=2 loops=3)
                    Buckets: 1024  Batches: 1  Memory Usage: 9kB
                    Buffers: shared hit=3
                    ->  Seq Scan on account  (cost=0.00..14.90 rows=490 width=48) (actual time=0.021..0.022 rows=2 loops=3)
                          Buffers: shared hit=3
Planning Time: 0.288 ms
Execution Time: 48.399 ms
```
