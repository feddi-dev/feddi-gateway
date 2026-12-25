# Query execution performance

## Latest results

[Spring integration optimizations](06-progress-log.md#spring-integration-costs-december-25-2026)
improved throughput 9.1% and reduced p95 12.0% with integrations enabled. In a separate
comparison against the optimized default, enabling the integrations still cost 10.6%
throughput and raised p95 40.4% at 50 continuous users. Keep them opt-in.
[Follow-up tests](06-progress-log.md#spring-integration-validation) verified collector
export and circuit recovery and led to a fix for duplicate OAuth2 renewals.

[Outbound Spring integrations](06-progress-log.md#outbound-spring-integrations-december-24-2026)
showed no consistent regression with the default build in two pairs against PR 146.
Before optimization, enabling the optional integrations reduced throughput 18.0% and
increased p95 60.1% on the constant heavy query. OAuth2 token acquisition was outside this test.

[PR 146 versus Fusion 16.8.2 Native AOT](06-progress-log.md#pr-146-versus-fusion-native-aot-december-24-2026)
measured 10.5% higher constant throughput and 16.5% higher burst throughput for feddi
in two same-host AWS pairs. Throughput was similar with simulated subgraph latency.
Fusion used less memory and had lower p99.9 at constant and burst load.

[Default HTTP transport validation](06-progress-log.md#default-http-transport-validation-december-24-2026)
measured 8.5% higher throughput and 25.3% lower p95 on the heavy query. Its median rose
26.6% with 50 continuous users and improved in both scheduled-rate pairs. Five-product
throughput increased 22.2%. See the overload results and rollback guidance before rollout.

The [earlier opt-in study](06-progress-log.md#managed-direct-http-validation-december-24-2026)
used a tuned Reviews connection limit on both builds.

[Direct HTTP studies](18-direct-http-studies.md) cover the experiments behind that change: the three
transport prototypes, where the heavy-query median comes from, per-subgraph connection limits and
automatic limits. Two Reviews connections per event loop lowered the median and raised p95.
Low fixed and automatic limits lost throughput when a subgraph became slower.

[The profile after PR 145](06-progress-log.md#aws-profile-after-pr-145-december-22-2026)
led to [list writing and lookup traversal experiments](06-progress-log.md#list-writing-and-lookup-traversal-december-22-2026).
Neither improved throughput or CPU per request.

[Selection-aware parsing validation](06-progress-log.md#selection-aware-parsing-validation-december-22-2026)
measured 2.65% higher heavy-query throughput and 2.99% lower p95 across two AWS pairs.
Five-product throughput fell 0.36%. The [prototype](06-progress-log.md#selection-aware-response-storage-december-21-2026)
showed higher peak RSS, which did not recur with the revised build.

[Vector-only JSON string scanning](06-progress-log.md#vector-only-json-scanner-december-21-2026)
measured 6,266 vs 6,175 requests/s on main with four k6 hardware threads. In this single
AWS pair p95 fell 5.1%, estimated CPU per request fell 2.6% and median latency rose 3.5%.
Earlier measurements below used two k6 threads and a different gateway baseline.

[Single-pass entity lookups and response storage, December 21](16-response-storage.md)

The candidate reader improved median heavy-query throughput from 5,375 to 5,484 requests/s,
against 5,592 for Fusion 16.8.2 Native AOT. Estimated gateway CPU per request fell 4.7%.
On the smaller five-product query, throughput was flat and p95 rose from 9.73 to 10.39 ms
at 50 concurrent users. A [fresh-host comparison](17-product-latency.md) reversed the p95
ordering. Moving lookup bindings into the schedule showed no consistent improvement.

## Previous release comparison

[December 2026 experiments against Fusion 16.8.2 Native AOT](14-fusion-16-8.md) · [PR #142](https://github.com/feddi-dev/feddi-gateway/pull/142)

Grouped entity merges improved median constant throughput by 1.1% in three runs per build. On-demand heap
paging reduced peak RSS from 2,281 to 1,335 MiB in the final constant comparison. See the report for
all three workloads, discarded experiments and measurement limits.

## Earlier milestones

| | |
|---|---|
| Branch | `perf/query-execution` (from `main` @ `912aeb5`) |
| Original work plan | 7 CPU (done: 5 Spring e2e, 0 tests, 1 plan cache, 2 entity dedup, 3a shared calls, 4 batching, 7.1 JSONL parsing; 8 calls). Step 6 (planner v2) is done on `perf/planner-v2`, waiting for review: all Fusion planner tests green, spec check of composition, refactoring ([11-planner-v2.md](11-planner-v2.md)) |
| Fusion 16.7 gap (`perf/exp-combined`) | done: subgraph timeout on the event loop, pooled response buffer, per-event-loop subgraph pools, unboxed response path indices (requirement arrays reverted as noise): 0.97 / 0.84 / 0.95 of Fusion (constant / latency / burst); with functional endpoint, compact headers and alias with exact copies 1.03 / 0.89 / 0.99 (final run against Fusion 16.7.0; `variables` 1.01 / 0.84 / 0.99). Merged alias lookups and fewer Reactor operators measured and dropped. Fixed latency was still open at that point ([13-fusion-16-7-gap.md](13-fusion-16-7-gap.md)) |
| Benchmark result (published, commit `5ff8b61`) | Rust subgraphs: wrong results · .NET subgraphs: ~19 RPS (leaders ~2,400–2,900) · Burst: not run |

## Files

| File | Contents |
|---|---|
| [01-benchmark.md](01-benchmark.md) | What the benchmark measures: the query, data, test modes and published results |
| [02-feddi-current.md](02-feddi-current.md) | How feddi plans and executes today, why it is slow, and what the tests cover |
| [03-reference-fusion.md](03-reference-fusion.md) | ChilliCream Fusion's planner and what to adopt from it |
| [04-reference-hive.md](04-reference-hive.md) | The Guild Hive Router's planner and what to cherry-pick from it |
| [05-plan.md](05-plan.md) | Step-by-step plan, workflow and open decisions |
| [06-progress-log.md](06-progress-log.md) | Measurements and notes after each step |
| [07-batching.md](07-batching.md) | Batching research (specs, servers) and decisions: server-agnostic, `none \| alias \| variables` |
| [08-java-ecosystem.md](08-java-ecosystem.md) | Java subgraph tuning guide and the graphql-java / Spring follow-up track |
| [09-architecture.md](09-architecture.md) | Target architecture: plan cache, optimizer passes, dedup, batching, transport |
| [10-review-notes.md](10-review-notes.md) | Self-review: sabotage checks of the tests, fixes, open questions for Andi |
| [11-planner-v2.md](11-planner-v2.md) | Planner v2: Fusion parity, spec readings and composition changes, release notes, performance, review and open questions |
| [12-rps.md](12-rps.md) | Request throughput on `perf/rps`: results against ChilliCream's Fusion federation gateway, changes, release notes |
| [13-fusion-16-7-gap.md](13-fusion-16-7-gap.md) | Fusion 16.7 leads again: what it changed, where feddi's CPU and memory go, plan for the five topics |
| [14-fusion-16-8.md](14-fusion-16-8.md) | December 2026 AWS comparison, grouped merges, heap settings and follow-up experiments |
| [18-direct-http-studies.md](18-direct-http-studies.md) | Studies behind direct HTTP: transport prototypes, median latency, connection limits and automatic limits |

## Initial findings before optimization

- feddi makes **one HTTP request per entity** for every lookup step, never removes duplicate entities, and never
  merges identical lookup steps. For the benchmark query that adds up to roughly 500 subgraph calls per request,
  while Fusion and Hive make about 10–15 batched calls.
- feddi also re-plans every request (there is no plan cache).
- The fix, in order: plan cache, remove duplicate entities, merge identical steps, batch lookups (alias for any
  server, variables where supported), then a cost-based planner modelled on Fusion. feddi stays server-agnostic.
- Fusion implements the same composite-schema spec as feddi, so it is the base design. Hive Router contributes the repeat-until-stable merge passes and entity dedup.
