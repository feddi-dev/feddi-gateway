# Fusion 16.8.2 comparison, December 20, 2026

[PR #142](https://github.com/feddi-dev/feddi-gateway/pull/142) combines two independent changes.
Grouping repeated lookup results by step improved median throughput by **1.1%** in a controlled comparison.
Letting the JVM touch heap pages on demand cut peak resident memory by **41%** in the final constant run.

## End-to-end comparison

Each cell below comes from one measured run after warmup. Treat small differences as directional.
The [progress log](06-progress-log.md#december-2026) records the individual AWS runs and commits.

| Workload | Main `3a07f29` RPS | Combined `fcf3350` RPS | Fusion 16.8.2 .NET 11 AOT RPS | Main → combined p95 | Main → combined peak RSS |
|---|---:|---:|---:|---:|---:|
| Constant, 50 users | 5,253 | 5,326 | 5,573 | 24.17 → 23.57 ms | 2,281 → 1,335 MiB |
| Fixed latency, 4 ms per subgraph call | 2,304 | 2,319 | 2,318 | 27.42 → 27.06 ms | 2,279 → 1,320 MiB |
| Burst, up to 500 users | 4,433 | 4,456 | 4,553 | 133.64 → 130.18 ms | 2,290 → 1,335 MiB |

Fusion led by 247 RPS in constant mode and 97 RPS in burst. The fixed-latency results were effectively tied.
The load generator used about 99% of its assigned CPU during burst. That limits what burst throughput can
tell us about the gateway alone. Fusion's peak RSS was 80, 72 and 87 MiB respectively.

## Why we kept these changes

**Merge once per group.** The executor already deduplicated network requests. It still allocated a result,
unwrapped the lookup and acquired the merge lock for every response position. The new code groups positions
of the same entity within a step. It distributes the fields to each position, keeps mutable data isolated
across steps and reports subgraph errors once. The serialized heavy query matched the monolith in all three
batching modes.

| Constant workload, pre-touch disabled in both builds | Individual RPS | Median RPS | Median gateway CPU per request |
|---|---|---:|---:|
| Control `3a07f29` | 5,251 / 5,248 / 5,237 | 5,248 | 0.695 ms |
| Grouped merges `8219ef3` | 5,293 / 5,304 / 5,329 | 5,304 | 0.677 ms |

CPU time is estimated from average utilization across four assigned logical CPUs divided by throughput.
The three runs per build support a modest improvement on this workload. As a check on low-duplication traffic,
we queried five distinct products with inventory and reviews after an EC2 restart. Both builds ran again on
that host. Main reached 13,483 RPS and the combined build reached 13,418 (−0.5%). One pair cannot establish
a regression or rule one out.

**Touch heap pages on demand.** With only this setting changed, constant and burst throughput were 5,251 and
4,432 RPS. Peak RSS was 1,298 and 1,304 MiB. Both launchers retain the 2 GiB heap and 1 GiB young generation.
Memory can grow over longer runs, and cold requests can incur first-touch page faults. Operators can restore
startup pre-touch with `JAVA_OPTS=-XX:+AlwaysPreTouch`.

## Experiments left out

| Experiment | Evidence and decision |
|---|---|
| Reuse serialized nested lists | Matching the last list by identity, type and selection at each depth reused zero bytes in the local fixture. Equal content did not imply shared identity. |
| Reuse candidate variable maps | The alias fixture allocated 27 candidate maps for 335 positions. Constant throughput was flat at 5,255 RPS. |
| Group by a single required key | 5,259 RPS. The extra specialization did not earn its complexity. |
| Resume word scanning after JSON escapes | 5,218 RPS vs 5,251 with the same heap settings. No demonstrated gain. |
| Reduce the young generation to 512 MiB | Constant peak RSS fell to 805 MiB and burst to 853 MiB. Constant throughput was 5,202 RPS. Keep the larger young generation pending more evidence on the trade-off. |

## Reproducing the comparison

- Use the [pinned benchmark](https://github.com/ChilliCream/graphql-federation-benchmarks/tree/98a624a1965ea2da0066766b327b58dd6998a534)
  on a staging `c6a.4xlarge` with the 16-vCPU affinity profile. The benchmark used alias batching, JDK 25,
  HotChocolate 16.8.0 subgraphs and the default warmup and measurement durations.
- Set `BENCH_GATEWAY_VERSION=16.8.2`, `BENCH_GATEWAY_DOTNET=11` and `BENCH_GATEWAY_AOT=1` for Fusion.
  Verify the native executable and the version. The session used a temporary runner with these settings.
  The stock staging runner at the time selected JIT.
- For feddi, verify the actual source SHA. The upstream installer retained its original release label even
  when a different SHA was built. Compare the same JVM flags when isolating an executor change.
- All 26 completed k6 summaries passed checks and recorded zero HTTP failures. A Fusion build failure
  required a separate latency run. Profiling was separate from the throughput comparison.
- The combined branch passed 2,367 tests with one skipped. Engine Checkstyle passed.

## Remaining questions

The baseline JFR recording attributed 5.9% of sampled methods to JSON object parsing, 5.5% to compact map
lookups and 4.9% to string scanning. A future experiment could compile field positions into the execution
plan, accounting for fields added during later merges. Test it on distinct entities, nullable fields and
type-dependent selections as well as the heavy query. This session did not measure compiled layouts.
