# Response objects and entity traversal, December 21, 2026

Keep the merged gateway unchanged. Three independent candidates ran against `dc96663`
on one AWS staging c6a.8xlarge. Benchmark `98a624a` used four hardware threads each
for k6 and the gateway, eight for .NET subgraphs, default JVM settings, 50 virtual
users and 120 seconds of constant load after warmup. Run IDs are UTC on December 22.
All checks passed with zero HTTP failures and no dropped iterations. These runs
compare feddi builds only.

| Run | Build | Requests/s | p50 ms | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|---:|
| 032939 | Main `dc96663` | 6,367 | 4.40 | 22.07 | 0.617 | 1,331 |
| 033953 | Reuse strings `2a97bc5` | 6,294 | 4.54 | 21.94 | 0.626 | 1,337 |
| 034745 | Six slots `e40a111` | 6,410 | 4.36 | 21.74 | 0.614 | 1,328 |
| 035536 | Six slots `e40a111` | 6,388 | 4.53 | 21.44 | 0.615 | 1,319 |
| 040324 | Main `dc96663` | 6,465 | 4.38 | 21.42 | 0.608 | 1,330 |
| 041118 | Group during traversal `f46b446` | 6,343 | 4.40 | 22.08 | 0.622 | 1,350 |

- A 16-slot per-input cache reused exact quoted string tokens. CPU per request rose
  1.5% against the first control. The small p95 difference did not justify the cache.
- Starting parsed maps with six slots instead of eight gained 0.68% throughput in the
  first comparison and lost 1.19% in reverse order. The CPU result also reversed.
- Grouping entities as the executor traversed the response removed an intermediate
  list. Throughput fell 1.88% against the adjacent control and CPU per request rose 2.27%.

All candidates passed engine tests and Checkstyle. No candidate advanced to small-query
validation. The instance and root volume were removed.

## What could be shared

The executor already tracks direct merge destinations in `Positions`. A local
instrumented run of `serializedHeavyQueryMatchesMonolith` on main passed all three
batching modes. In each, 11 calls to select parent contexts visited 335 positions
across seven distinct paths. Four product paths were each traversed twice, with
5, 12, 22 and 96 targets respectively. These are counts, not timing measurements.

Up to 135 repeated visits might be avoidable. First check which lookups share the same
dependencies, type conditions and view of the response. Share immutable target lists
only where later merges cannot invalidate membership or order. Keep each step's
variable binding, error handling and result distribution independent.
