# 200-link bi-sync benchmarks

Measured after the live environment change, comparing compiler `18dcf7c29c665c6b72849e1b1469e1890df79aeb` and `13226e68af47343c8a90903ab806ada70430d382`. Both used infrastructure `12112d2bd937dd968f143bcd85f9656ed026ddb3`, isolated committed compiler snapshots, the same machine, and sequential JVM runs. Startup was outside timed phases. Three samples per variant followed one 10-link warmup. This is a small comparison, not a statistical performance guarantee.

The retained legacy compiler benchmark file exposes five modes; several use retired APIs and are not verified runnable. This new benchmark uses current parser/compiler APIs.

## Lain fixture

The harness generates 201 named cells and 200 adjacent `<->` expressions inside `let-cell`, then returns `c200`. The seeded variant adds `(<-> c0 1)`. The late-input variant omits that expression, waits for initial topology to settle, and injects ordinary `1` into the canonical `c0` binding. Links are compiled from Lain, not manually installed by the harness.

```clojure
(let-cell [c0 c1 c2]
  (<-> c0 1)
  (<-> c0 c1)
  (<-> c1 c2)
  c2)
;; The measured fixture generates the same shape through c200.
```

## Ordinary bi-sync comparison

Medians from three measured samples:

| Seeded chain | Baseline | Live-slot compiler |
|---|---:|---:|
| Compilation | 575.911 ms | 734.374 ms |
| Initial propagation | 943.366 ms | 2534.793 ms |
| Rerun all initial propagators | 6.419 ms | 383.718 ms |
| Cells | 1562 | 1766 |
| Propagators | 1916 | 2324 |

The new version adds 408 propagators (21.3%) and 204 cells. Initial propagation is 2.69 times slower. This is an unresolved performance regression; its cause has not been profiled. Correctness-suite acceptance does not establish performance parity.

| Late-input chain | Baseline | Live-slot compiler |
|---|---:|---:|
| Compilation | 535.481 ms | 698.288 ms |
| Initial propagation | 898.558 ms | 2502.555 ms |
| Input delivery and propagation | 15.164 ms | 14.038 ms |
| Rerun all initial propagators | 3.755 ms | 383.760 ms |
| Cells | 1557 | 1761 |
| Propagators | 1909 | 2317 |

Both variants returned 1. Late input added no cells or propagators. Equivalent reactivation also added no topology. Rerunning all initial propagators is not an incremental input update. Ordinary late-input delivery is not a populated-value replacement or a TTMS update.

Every phase stayed within its independent 3000 ms deadline. Compilation plus initial propagation exceeds 3000 ms in the live-slot version; the aggregate is not claimed to meet that deadline.

Harness: [bi_sync_200.clj](../dev/bench/bi_sync_200.clj). Raw [baseline](../reports/bi-sync-200-baseline.edn) and [current](../reports/bi-sync-200-current.edn) samples; [JSON comparison](../reports/bi-sync-200-comparison.json). Run the script with `src` on the classpath from each isolated compiler revision, using the same pinned infrastructure.

## TTMS grounding and separate probe

KIROSHI's canonical constraint `:constraint/ttms-compacts-by-support-dominance` was read at model revision 524 from `/Users/linpandi/cloj-leapfrog`: active/current, approved by linpandi, evidence needs-verification. TTMS means Temporary Truth Maintenance System, not distributed TMS. It preserves source-cell identity and timestamps, compacts support-dominated observations, and supports withdrawal/recovery. The older worktree model does not contain this fact. No model changes or receipts were submitted.

The separated compiler's pinned infrastructure lacks TTMS support and support-collection modules. A temporary namespace-only compiler adapter was attempted against a shared canonical TTMS-enabled source snapshot. Loading the baseline failed because that snapshot lacks `extend-propagator-outputs`, required by returned-output lowering. The current revision requires the same contract, so its comparison was not run. No kernel patch was made to bridge that mismatch. [Blocked log](../reports/ttms-bi-sync-200-blocked.log).

An independently labeled probe ran the same Lain chain through the existing canonical compiler-2 in the copied TTMS-enabled monorepo source snapshot. That snapshot includes working-tree code and is not a committed separated-repository dependency. Relevant [source SHA-256 hashes](../reports/ttms-bi-sync-source-hashes.json) accompany the log; they are not KIROSHI committed evidence receipts.

| Operation | Milliseconds | Result |
|---|---:|---|
| Compilation | 315.398 | pass |
| Initial propagation | 1664.092 | pass |
| First value: 1 at timestamp 1 | 100.106 | pass |
| Replacement: 2 at timestamp 2 | 110.160 | pass |
| Withdrawal at timestamp 3 | 98.027 | pass |
| Recovery: 3 at timestamp 4 | 93.427 | pass |

Each final output retained exactly the injection-cell NodeId, timestamp, and status. Withdrawal produced an unusable result. Each output had one compacted observation. Topology remained 1553 cells and 1907 propagators throughout. These are single-run timings, not medians. Each measured operation had a 3000 ms limit.

Harness: [canonical_ttms_bi_sync_200.clj](../dev/bench/canonical_ttms_bi_sync_200.clj). Run from the canonical TTMS-enabled monorepo snapshot with its existing dependencies. It deliberately imports canonical `propagators.compiler-2` namespaces and cannot run against this compiler's pinned infrastructure. [Raw passing log](../reports/ttms-bi-sync-200-canonical.log).

Required check outcomes: ordinary baseline/current correctness, stable topology, incremental delivery, and per-phase budget passed; canonical TTMS source support, compaction, withdrawal/recovery, stable topology, and budget passed; separated baseline TTMS compatibility blocked; separated current TTMS comparison not run. The canonical result does not verify TTMS compatibility or timings for either separated compiler revision. No production code, dependency pins, or unrelated source-loader work changed for these probes.
