# Progress log

Add an entry after each step. Call counts come from the heavy-query call-count test (exact). RPS comes from local
benchmark runs (relative only; note the machine and settings).

| Date | Commit | Step | Subgraph calls / heavy query | Local RPS (feddi / fusion) | Notes |
|---|---|---|---|---|---|
| 2026-10-03 | `912aeb5` | baseline | ~500 (estimated, not yet measured) | — | Published: 19 RPS (.NET, Synthetic), wrong results with Rust subgraphs, at `5ff8b61` |
| 2026-10-04 | step 0 | baseline measured | **337** (13 plan steps; accounts 60, inventory 135, products 131, reviews 11) | — | `BenchmarkHeavyQueryTest`: full heavy query matches a monolith oracle, also with random subgraph completion order (20 runs). The `topProducts` mis-plan from the published run is **no longer reproducible** on `main`. Budget `MAX_SUBGRAPH_CALLS = 337` |
| 2026-10-04 | step 0 | local benchmark baseline | 337 | **22.6** / — | `scripts/local-benchmark.sh` (Rust subgraphs in Docker, 50 VUs, 30 s, MacBook 8 cores). 100% checks passed with Rust subgraphs. Latency med 715 ms, p95 6.6 s, max 17.8 s. No Fusion comparison (needs .NET) |
| 2026-10-04 | `9254078` | 1. plan cache | 337 (unchanged; cache saves CPU, not calls) | **31.1** / — | Same setup as baseline. p95 2.9 s (was 6.6 s), max 4.4 s (was 17.8 s); median 1.24 s (was 0.72 s; single runs are noisy). Also fixed a race in a test helper (`ExecutingMockSubgraphClient`) that made `NestedEntityTargetTest` flaky |
| 2026-10-04 | `32dfe70` | 2. entity dedup | **26** (accounts 3, inventory 8, products 4, reviews 11) | **387.9** / — | Same setup. Median 106 ms, p95 211 ms, max 723 ms; 100% checks. Each unique entity fetched once per step; extra positions get deep copies; failed calls reported once |
| 2026-10-04 | `7bed47c` | 3a. share identical calls per request | **20** (accounts 2, inventory 5, products 2, reviews 11) | **456.8** / — | `SharedCallSubgraphClient`: identical query calls (subgraph + operation + variables) from different plan steps run once per request; extra consumers get deep copies; mutations never shared. Known gap: `ExecutionListener.onSubgraphFetchComplete` still fires per consumer, fixed with batch metrics in step 4. CI coverage gate fixed with `DependentStepExecutionTest` |
| 2026-10-04 | `6f26561` | 4.1–4.3 batching in the engine | **8** with `alias` or `variables` (2 per subgraph); 20 with `none` | — (needs 4.4 for `variables` over HTTP) | `BatchingOptions` (`batching: none \| alias \| variables`, `batch-max-size`, default none/64) per subgraph; `AliasBatch` rewriter with power-of-two padding; `SubgraphClient.executeBatch` default methods (engine + extension SPI); `ListeningSubgraphClient` reports real requests and batch sizes (`onSubgraphBatch`) |
| 2026-10-04 | `3eeb564` | 4.4 variable batching over HTTP | 8 | **652.7** (variables) / 417.4 (alias) / 456.8 (none) | `DefaultSubgraphClient.executeBatch`: `variables` array, JSONL (`variableIndex`) or JSON-array response. Async capability check on reload; unsupported → falls back to `alias` with an ERROR log; unreachable → unchanged. `scripts/local-benchmark.sh` takes `FEDDI_BATCHING` |
| 2026-10-04 | `3eeb564` | Real-World mode (4 ms per subgraph call) | 8 | **555.4** (variables) / 481.4 (alias) / 411.0 (none) | Same machine. In Synthetic mode alias is slower than none: the gateway is CPU-bound and builds + prints the aliased operation on every request → cache it next |
| 2026-10-04 | `4c77925` | 4.5 cache operation texts and alias templates | 8 | **689.5** (alias) / 656.1 (variables) / 496.4 (none) | `OperationTexts` (bounded identity cache for printed operations, used by the HTTP client and call sharing) and cached `AliasBatch` templates per (operation, copies): alias +65%, now level with variables |
| 2026-10-04 | `ee07893` | 5. Spring for GraphQL e2e subgraph | — | — | `e2e-tests/spring-subgraph` ("inventory", plain Spring for GraphQL) in the e2e Docker setup. Verified: Spring returns HTTP 400 for a variables array; `none` → 3 requests for 3 products, `alias` → 1 request, both with correct results. The e2e gateway uses a custom `SubgraphClient` without `executeBatch`: `variables` falls back to per-entity requests (correct results) and now logs a warning; alias batching works through the custom client because the rewrite happens in the engine. Merged `main` (`SubgraphRequestHeaderCustomizer`): batches and the probe apply the customizer |
| 2026-10-05 | `fc77434` | review + #55/#56 merged, `fanOut` copy removed | 8 / 20 | A/B vs `7edf00e`, `variables`, alternating runs on a **busy machine** (load 40–70): old 125.3 / 109.4, **new 174.2 / 145.4** (~+35–40%) | Absolute numbers not comparable with earlier rows (those ran on an idle machine at night: 656 for `7edf00e`). Removing the deep copy in `fanOut` and the dead fallbacks is the likely gain |
| 2026-10-05 | review | external review P1: call sharing copies for every consumer | 8 / 20 | — | `SharedCallSubgraphClient` handed the cached result itself to the first consumer; the executor merges it into the response and later steps write into it, so a consumer subscribing later (same lookup at a deeper plan level) could copy those fields (and race with the writes). Now every consumer gets a copy and the cached result stays untouched. Test: `laterConsumerDoesNotSeeChangesOfEarlierConsumer` (fails without the fix) |
| 2026-10-05 | review | external review P3: inconclusive batching probe keeps `variables` | 8 / 20 | — | The probe treated every non-2xx as "unsupported" and fell back to `alias` until the next reload. It carries no client `Authorization`, so a subgraph requiring forwarded user auth always answered 401 and was always downgraded. Now 401, 403, 408, 429 and 5xx are inconclusive (warning, mode kept, like an unreachable subgraph); other 4xx or an invalid 2xx response still mean unsupported. Parameterized tests over the statuses |
| 2026-10-05 | review | external review P2: `SubgraphClient.executeBatch` abstract (breaking) | 8 / 20 | — | The `default` fallback failed the whole batch when one request failed, and wrappers overriding only `execute` silently lost variable batching. Now abstract; `SubgraphClient.executeEach` sends one request per variable set and keeps failures per entity. Needed first: lookup responses with `data: null` dropped their GraphQL errors (also on `main`, fixed here in `4bfe1d5`). Release note: custom clients must implement `executeBatch` and are no longer lambdas |
| 2026-10-05 | review | second review: `executeEach` catches thrown exceptions; timeout limitation documented | 8 / 20 | — | A custom client that threw in `execute` (instead of returning `Mono.error`) failed the whole batch: `Mono.defer` now turns it into a per-entity error. The batch-wide timeout with `executeEach` is documented (Javadoc, startup warning) instead of fixed: it only affects clients without variable batching configured with `variables` |
| 2026-10-05 | review | second review: unsupported `batching: variables` rejects the definition | 8 / 20 | — | The gateway went live before the check finished, so batched lookups to a subgraph without variable batching failed until the fallback to `alias` kicked in (up to the 10 s check timeout). Misconfiguration is now an error: `reload` returns a `Mono`, verifies first and only then activates the gateway; unsupported → `FeddiGatewayDefinitionException` (startup fails, updates keep the active gateway). Inconclusive/unreachable still accepted. Fallback and `FeddiGatewayHolder.replace` removed |
| 2026-10-06 | review | third review: ZIP upload waits for activation; updates kept during slow reloads | 8 / 20 | — | Regressions from the async reload: the upload returned success before activation (and never saw reload errors, also on `main`), and a second update during a pending check failed with `FAIL_OVERFLOW` (`concatMap` requests one at a time; the sink has no buffer). Upload now calls the reload service and responds after activation (200), with the error (400, active config kept) or 409 while another upload is activating; the default source only stores the active definition. The manager uses `onBackpressureLatest()`, so the newest pending definition is applied next. The CLI is unaffected (it talks to the platform, which the gateway polls) |
| 2026-10-06 | review | fourth review: upload guard released before completion; e2e for rejected variable batching | 8 / 20 | — | `doFinally` released the upload guard after the downstream saw completion, so a chained upload was rejected as concurrent (`doOnTerminate` + `doOnCancel` now). New e2e container `feddi-gateway-default` (same jar, no extension JARs → built-in client): uploading `batching: variables` for the Spring subgraph is rejected with 400 and the message, the previous `alias` config stays active (1 request) |
| 2026-10-06 | review | fourth review: unused `onSubgraphBatch` removed | 8 / 20 | — | The callback fired only for `variables` (alias batches go through `execute`), and no listener implemented it: the planned batch-size metric was never built. Removed; build callback and metric together if needed. Also covered the upload guard's cancellation cleanup (CI coverage gate) |
| 2026-10-10 | step 7 | 7.1 parse JSONL batch responses from bytes | 8 / 20 | A/B vs `24cee47`, `variables`, one run each: **1235 vs 921** req/s (median 36 vs 47 ms); reversed order: **1461 vs 1231** (median 31 vs 37 ms) | JFR under the benchmark load: `DefaultSubgraphClient.parseBatchResponse` took 19% of the gateway's CPU, 12% of it `String.split("\\R")` (no single-character fast path, the regex engine runs over every response character) plus a second parse per line. Now one Jackson `MappingIterator` reads the JSON lines straight from the response bytes; the JSON-array form is unchanged. Setup: subgraphs, gateway and k6 in one Docker network namespace (like the benchmark machine), absolute numbers depend on machine load |
| 2026-10-10 | `perf/planner-v2` | 6. planner v2 (replaces v1 in place) | 8 / 20 (unchanged, 13 plan steps) | idle-machine A/B vs v1, 2 rounds: **897 / 892 vs 865 / 903** req/s | All 91 imported Fusion planner tests: 72 planned with the monolith's data, 19 rejected for spec reasons (`spec-rejections.yaml`); 72/72 with no more steps or depth than Fusion (v1: 47 of 91 planned). Satisfiability rewritten to the spec algorithm. Oracle (feddi vs monolith on deterministic data) and random graphs added. Planning the heavy query 0.64 ms (v1 0.69 ms) after removing two hot spots; `ResponseFieldOrder` cache (~10% CPU). Details: [11-planner-v2.md](11-planner-v2.md) |
| 2026-10-11 | `8bca513` | 6. planner v2 follow-up | 8 / 20 (unchanged) | idle machine, 4 rounds alternating: v2 **878 / 858 / 850 / 981** vs v1 **824 / 799 / 849 / 923** req/s | Spec check of all 66 composition error codes (all reported now; enum value mismatch, argument intersection, lookup keys per possible type, ...). New: `@require` on root and interface fields, aliases for keys whose response key has another shape (FieldsConflict), mutation fields executed in order, `@skip`/`@include` on variables evaluated before planning (plan cache per condition values). Refactoring: `OperationPlanner` 3184 → 341 lines (split into PlanningContext, RequirementPlanner, FieldPathSelector, PlanAssembler, ...), one selection-map walker for the composition rules; main code -1016 lines net. Random graph generator with switchable scenarios found 4 bugs (fixed); 2000 seeds pass. Full suite incl. e2e green |
| 2026-10-11 | `perf/planner-v2` | 6. planner v2: directive handling removed | 8 / 20 (unchanged) | not measured (no plan changes) | `@skip`/`@include` (the only executable directives) are always evaluated before planning, so the planner, `SubgraphPlan`, `SelectionNode` and the operation model no longer carry directives; the conditional safeguards (separate fragments per condition, combined conditions of nested fragments, no key reuse of conditional fields) are removed. A condition variable without a value is a request error. Fusion parity and the oracle unchanged; 1000 random seeds pass |
| 2026-10-12 | `perf/planner-v2` | 6. planner v2: `@require` nullability and null propagation | 8 / 20 (unchanged) | not measured (one walk over the response) | Null key/`@require` values for non-null variables skip the lookup, nullable ones are sent (as in ChilliCream's Fusion federation gateway; #46's cases 1, 2, 4). Nulls in non-null fields propagate to the nearest nullable parent with an error (case 3 corrected). `ExecutorTest` now checks that expected subgraph calls were made |
| 2026-10-15 | `perf/planner-v2` | fix: variable batching probe | 8 / 20 (unchanged) | ChilliCream k6 checks 100% against HotChocolate 16.6.8 subgraphs (locally) | The benchmark harness moved its subgraphs to HotChocolate 16.6.8, which answers an operation without variables once. The probe (`{ __typename }` with two empty variable sets) took the subgraphs for unsupported, and the strict check rejected the definition: the gateway did not start (k6: 100% failed, 0 bytes). The probe now uses a variable, and a subgraph whose check says it lacks variable batching gets `alias` batching with an error in the log instead of making the definition invalid (the gateway always starts) |
| 2026-10-30 | `perf/fusion-gap` | 13.1 subgraph timeout on the calling event loop | 8 / 20 (unchanged) | AWS A/B with 13.2, see 13.2 | `Mono.timeout` scheduled and cancelled a task on `Schedulers.parallel()` for every subgraph call (2.2% of CPU in the AWS profile, cross-thread hops). A call started on a Netty event loop now uses that loop as the timer (one cached scheduler per loop); off a loop it keeps `Schedulers.parallel()`. Like Fusion #10712. Details: [13-fusion-16-7-gap.md](13-fusion-16-7-gap.md) |
| 2026-10-30 | `perf/fusion-gap` | 13.2 response in a pooled server buffer | 8 / 20 (unchanged) | AWS `20261031-053442` (`a953dfd`) vs baseline `20261031-040947` (`0e736fd`), 5 runs: constant **3,943 vs 3,902**, constant-latency 1,696 vs 1,696, burst **4,128 vs 4,043** req/s; Fusion 4,720 / 2,034 / 4,379 | `ResponseWriter` allocated a new `JsonBuffer` array of the response's size (~100 KB) per request: 19% of allocation in the AWS profile. It now writes into a per-thread scratch buffer and hands the bytes to a `ResponseWriter.Sink`, which must copy them; the controller copies into a pooled direct buffer from the response's buffer factory (Netty copied the wrapped heap array into one before the socket write anyway). The `Output` methods copy into an array of their own. A sink that writes another response on the same thread gets a buffer of its own; virtual threads never use the scratch buffer |
| 2026-10-31 | `perf/exp-combined` | 13.3 experiments: per-event-loop subgraph pools and smaller fixes | 8 / 20 (unchanged) | AWS `20261031-112454` vs baseline `20261031-040947`: constant **4,589 vs 3,902** (CV 0.3% vs 7.6%), constant-latency 1,713 vs 1,696, burst **4,154 vs 4,043**; Fusion 4,720 / 2,034 / 4,379 | Each change measured on its own first (table in [13-fusion-16-7-gap.md](13-fusion-16-7-gap.md)). The big one: a connection pool per event loop, so a subgraph response is read on the loop of its request; before, the loops owning most pooled connections did most of the work and the gateway reached 76–94% of its cores from run to run. `maxConnections` is now per event loop (release note). Also unboxed path indices in `ResponseWriter` (`Integer.valueOf` was 3.4% of CPU) and requirements read as arrays. Dropped: shared key arrays for parsed objects (slower) |
| 2026-10-31 | `perf/exp-combined` | 13.4 compact object headers in the launcher defaults | 8 / 20 (unchanged) | AWS `20261031-163445` (with server observations off) vs `20261031-112454`: constant **4,658 vs 4,589**, constant-latency 1,703 vs 1,713, burst **4,265 vs 4,154**; 0.99 / 0.84 / 0.97 of Fusion | `-XX:+UseCompactObjectHeaders` (product option since JDK 25): 8-byte instead of 12-byte object headers, less heap per request. On `main` alone +1.5% burst (`20261031-072914`). Server request observations are switched off only in the benchmark's `start.sh` (Fusion collects none there), not in feddi's defaults |
| 2026-10-31 | `perf/exp-functional-endpoint` | 13.5 `/graphql` as a functional endpoint | 8 / 20 (unchanged) | AWS `20261031-175754` vs `20261031-163445` (same JVM options): constant **4,757 vs 4,658**, constant-latency 1,729 vs 1,703, burst **4,358 vs 4,265**; Fusion 4,720 / 2,034 / 4,379 | Spring took ~8% of the gateway's CPU in the profile of `main`; ~3.5% of it was the annotated controller (argument resolvers, data binder, request conditions) and Spring's Jackson decoder. A `RouterFunction` routes `POST /graphql` to the handler, which reads the body as bytes through the server's codecs (size limit and 413 unchanged) and parses it with Jackson. WebFlux and its features stay. `GraphQLEndpointIntegrationTest` covers 415, 400, 413, 503 and unknown request fields |
| 2026-11-01 | `perf/exp-combined` | 13.6 cleanup | 8 / 20 (unchanged) | not measured (no hot-path change) | Requirements as arrays reverted (measured as noise, `092741`). `ResponseWriter.Output` is `(json, errorCount)`: every `Output` is an exact copy since 13.2, so its separate length is gone; `Output::copy` is the copying sink |
| 2026-11-02 | `perf/alias-exact-copies` | 13.7 alias batching with one copy per entity | 8 / 20 (unchanged) | AWS `20261102-061903` (3 runs, `batching: alias`) vs `20261101-065724` (`variables`): constant **4,839 vs 4,757**, constant-latency 1,780 vs 1,764, burst 4,348 vs 4,404; 1.03 / 0.88 / 0.99 of Fusion | Padding the alias copies to a power of two is removed (the subgraph resolved the repeated copies too). Merged lookups per subgraph and round measured on top (`054758`): −6.1% / +5.1% / −2.9%, dropped. The benchmark's feddi config needs `batching: alias` for the gain |
| 2026-11-02 | `perf/alias-exact-copies` | 13.8 final comparison | 8 / 20 (unchanged) | AWS `20261102-070727` (`variables` + Fusion 16.7.0, 3 runs) and `082550` (`alias`, 3 runs), feddi `506b2e0`: `variables` 4,720 / 1,716 / 4,334, `alias` **4,822 / 1,811 / 4,334**, Fusion 4,689 / 2,045 / 4,370 | `alias` is 1.03 / 0.89 / 0.99 of Fusion, `variables` 1.01 / 0.84 / 0.99. Open: constant-latency |

## December 2026

See the [Fusion 16.8.2 report](14-fusion-16-8.md) for the matched controls, p95, memory and validation.
Six-digit run IDs use the UTC date prefix `20261220-` unless otherwise indicated.

| Date | Commit | Experiment | Subgraph calls | RPS | Notes |
|---|---|---|---|---|---|
| 2026-12-20 | `3a07f29` | 14.1 baseline on new staging image | — | AWS 5253 / 2304 / 4433 vs Fusion 16.8.2 AOT 5573 / 2318 / 4553 | Constant / fixed latency / burst throughout. Harness `98a624a`, .NET 11 Native AOT, alias batching. One measured run after warmup per mode. Runs 210248, 212746, 213903 (UTC). The first archive has three valid measurements before the Fusion latency build failed. Retried the missing modes separately. |
| 2026-12-20 | local probe, `5a65404`, `b9109f4` | 14.2 list caching and lookup keys | — | AWS 5255 and 5259 constant | Last-list identity caching reused 0 of 24,818 bytes in the executable heavy-query fixture. Scratch variable maps reduced candidate map constructions from 335 to 27 in alias mode but throughput was flat (214747). Direct single-key grouping was also flat (221103). Five distinct products on main vs scratch maps measured 13132 vs 13329 (215545, 220319), one pair. Dropped all three. |
| 2026-12-20 | `3a07f29`, `52d2d63` | 14.3 parser | — | AWS 5200 profiled, 5218 scanner | JFR 221849 showed readObject 5.9% and skipString 4.9% of method samples. Locating special bytes directly and resuming word scanning after escapes (223915) measured below the matching 5251 control with pre-touch off. Dropped. |
| 2026-12-20 | `e91b9bf` | 14.4 launcher | — | AWS 5251 / – / 4432 | Pre-touch off, otherwise identical 2 GiB heap and 1 GiB young generation (222642). Peak RSS 1298/1304 MiB vs 2281/2290 in constant/burst. Reducing the young generation to 512 MiB (224658) gave 805/853 MiB at 5202/4436 RPS. Retained 1 GiB. Resident memory can still grow under longer or different loads. |
| 2026-12-20 | `8219ef3` | 14.5 distribute and merge results per entity and step | — | AWS 5304 vs 5248 median constant | Both with pre-touch off. Grouped 5293, 5304, 5329 (225925, 230711) vs main 5251, 5248, 5237 (222642, 231816). Median gateway CPU per request estimated from four logical CPUs fell from 0.695 to 0.677 ms. Keep. |
| 2026-12-20 | `fcf3350` | 14.6 combined launcher and executor | — | AWS 5326 / 2319 / 4456 | 233046, one run per mode. Peak RSS 1335 / 1320 / 1335 MiB. p95 23.57 / 27.06 / 130.18 ms vs main 24.17 / 27.42 / 133.64 ms. After an EC2 restart, five distinct products with inventory and reviews gave 13483 main vs 13418 combined (Dec 21 UTC 005553, 010401). A single pair cannot resolve a 0.5% difference. All 26 k6 summaries had passing checks and zero HTTP failures. Verify the feddi SHA in the build log because the installer retains its original release label. |

## 16. Single-pass lookups and response storage, December 21, 2026

See [the run table and tradeoffs](16-response-storage.md) for all 38 AWS runs, the isolated replay
and the profile. All 44 k6 summaries passed. Tested each candidate on the same c6a.4xlarge.

| Revision | Experiment | Decision |
|---|---|---|
| `39a2859`, `bd6e8ef`, `34f88ed`, `7054c07` | Interleaved, inline, indexed and shared-plan storage | Drop. Fewer allocations in replay did not predict AWS improvements. |
| `d312133`, `d4961da`, `0b6b828`, `161ade7` | Share leaf arrays, direct output, numeric and string caching | Drop. No repeatable gain. |
| `ca215bd`, `de1282c` | Bind lookup variables and filter missing sources in one pass | Retain the consolidated implementation for review. Median 5,484 vs 5,375 RPS, p95 21.88 vs 23.53 ms. Five-product p95 increased 6.8% at 50 users. |
| `2412e70`, `99889e9`, `b6d002b`, `251c6db`, `e923202` | Alias metadata, result wrappers, leaf sharing, scheduling, scratch variables | Drop. No clear improvement over the new reader. |
| `18d4d4b`, `14d2b9a`, `b2f12da` | Traversal hints, grouped fields, JSON whitespace | Drop. The repeats did not establish an additional win. |

## 17. Five-product latency follow-up, December 21, 2026

[19 fresh-host measurements](17-product-latency.md) including 50-user repeats, two arrival rates,
gateway timing probes and the heavy query. At 50 users the reader measured 9.29 and 9.61 ms p95
against main at 11.81 and 11.03 ms. The previous regression did not reproduce. The schedule variant
`ef90659` failed to improve consistently on the reader. Retained the concurrent lookup test and
kept the execution change and timing probes off the review branch.

## Vector-only JSON scanner, December 21, 2026

The optional scanner on [the experiment branch](https://github.com/feddi-dev/feddi-gateway/commit/9049a27)
improved throughput by 3.36% and lowered CPU per request by 3.50% in
[two four-thread k6 pairs](https://github.com/feddi-dev/feddi-gateway/blob/2f5df27/docs/perf-query-execution/18-vector-scanning.md#four-k6-threads-december-21-2026).
The final build reuses that vector loop, removes the eight-byte scanner and enables
`jdk.incubator.vector` in the launchers. A single scalar loop handles the end of a string,
escapes and invalid control bytes. Direct JAR launches also require the module flag.

One fresh-host pair using the default launchers, benchmark `98a624a` and
[feddi-repo #433](https://github.com/feddi-dev/feddi-repo/pull/433). The AWS c6a.8xlarge
assigned four threads to k6, four to the gateway and eight to the .NET subgraphs.
Each build ran the constant workload with 50 users for 120 seconds after warmup.
Run IDs use UTC queue times.

| Build | Run | Requests/s | p50 ms | p95 ms | CPU ms/request | k6 CPU | Gateway CPU |
|---|---|---:|---:|---:|---:|---:|---:|
| Main `8b3c0c2` | 20261222-021327 | 6,175 | 4.47 | 22.89 | 0.639 | 60.6% | 98.7% |
| Vector only `6e2d4a5` | 20261222-021623 | 6,266 | 4.62 | 21.72 | 0.623 | 63.4% | 97.6% |

Throughput rose 1.47%, estimated CPU per request fell 2.61% and p95 fell 5.10%.
Median latency rose 3.49% (0.16 ms). Both runs passed response checks with zero HTTP
failures and no dropped iterations. The candidate log confirmed module activation.
The instance and volume were removed. One pair validates the packaged change and gives
a directional estimate. It cannot establish a difference between the two vector builds
or a current gap to Fusion.

### Vector scanner follow-up profile, December 21, 2026

AWS session `20261222-023613` profiled `9583d12` under constant load with four k6
threads. The run sustained 6,264 requests/s with 100% of checks passing and no HTTP
failures. Gateway utilization was 99% and k6 utilization was 60%. This single JFR
run identifies costs. Use the paired runs above to assess throughput changes.

In the 100-second sample starting at 02:42:50 UTC, `JsonTreeReader.readObject`
accounted for 8.38% of CPU samples and `CompactMap.indexOf` for 6.47%. The two
backing arrays allocated by the map constructor accounted for 21.06% of sampled
allocation weight. The October 31 experiment with shared key arrays was slower.

In the simulated fixture, none of the 391 completed objects matched an input object
after compact JSON serialization in any of the three batching modes. Merging and
field selection leave little opportunity to copy whole objects in this workload.
Other queries may preserve subtrees. No passthrough implementation was added.

## Selection-aware response storage, December 21, 2026

Prototype `fd14f15` on `perf/selection-aware-parsing`, compared with merged main `dc96663`.
The built-in subgraph client passes the operation to the JSON reader for individual
responses, JSON arrays and JSON lines. The reader verifies key prefixes before storing
values by position. Unexpected fields or ordering fall back to ordinary parsing from
the first mismatch. A map detaches shared keys on structural changes. Disjoint
selections can append values in bulk after checking the incoming keys, including
copied results. Overlapping keys still go through deep merge. The response writer
uses a projection only for the exact layout that produced it.

In an isolated correctness fixture, each batching mode used 335 bulk merges and
389 positional object writes. Alias mode parsed 410 objects with verified layouts,
and unbatched and variables modes each parsed 425. All three serialized responses
matched the monolith byte for byte. These counts used simulated responses with a
fresh plan per mode. The AWS binaries contained no instrumentation.

### AWS comparison

One staging c6a.8xlarge, benchmark `98a624a`, four k6 hardware threads, four gateway
threads and eight .NET subgraph threads. Default launchers, 50 virtual users and
120 seconds of closed-loop constant load per measurement after warmup. Run IDs use
UTC on December 22. All nine runs passed all response checks with zero HTTP failures
and no dropped iterations.

| Run | Query | Gateway | Requests/s | p50 ms | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---|---:|---:|---:|---:|---:|
| 061831 | Heavy | Main | 6,391 | 4.57 | 21.23 | 0.6153 | 1,306 |
| 062824 | Heavy | Prototype | 6,557 | 4.48 | 20.69 | 0.5968 | 1,357 |
| 063614 | Heavy | Prototype | 6,575 | 4.36 | 20.94 | 0.5967 | 1,367 |
| 064400 | Heavy | Main | 6,357 | 4.56 | 21.44 | 0.6201 | 1,323 |
| 065148 | Five products | Main | 14,787 | 1.59 | 13.97 | 0.2617 | 1,300 |
| 065945 | Five products | Prototype | 14,649 | 1.60 | 14.15 | 0.2648 | 1,306 |
| 070735 | Heavy | Fusion 16.8.2 .NET 11 Native AOT | 6,536 | 6.48 | 15.05 | 0.5775 | 68 |
| 071629 | Five products | Prototype | 14,663 | 1.60 | 14.51 | 0.2647 | 1,289 |
| 072430 | Five products | Main | 14,747 | 1.58 | 14.36 | 0.2636 | 1,291 |

The arithmetic means of the two runs per feddi build include both run orders.
For the heavy query, throughput improved 3.01%, CPU per request fell 3.39%, median
latency fell 3.07% and p95 fell 2.43%. Peak RSS rose 47 MiB. The prototype averaged
6,566 requests/s against 6,536 for Fusion. A 0.46% difference against one Fusion
measurement cannot establish a lead. Fusion had lower p95, CPU per request and RSS.

Both five-product comparisons favored main. Throughput fell 0.75%, CPU per request
rose about 0.8%, and p95 rose 0.17 ms (1.17%). The means describe this host and
workload. They do not establish performance at equal arrival rates or on all workloads.
Keep the branch for review. Investigate the extra work on short responses and memory
cost before rollout. No benchmark-specific execution path was added.

## Selection-aware parsing validation, December 22, 2026

[PR #145](https://github.com/feddi-dev/feddi-gateway/pull/145) compares `99d586e` with
`dc96663`. Later commits change tests and documentation only. The production version
bounds the selection cache, separates compilation from parsing, and keeps already
parsed values when the response stops matching a prediction.

The optimization applies to the built-in GraphQL client. It benefits repeated
objects with matching field order and disjoint merges. No query text, operation
name, subgraph or benchmark-specific field controls eligibility. Alternate wire
ordering, fragments, duplicate selections and oversized selections still use the
ordinary parser where prediction is unavailable. Custom clients can continue
returning ordinary maps.

The selection cache holds up to 1,024 operation entries before eviction. Compilation
considers at most 512 fields per operation, 64 levels, 64 fields per object and 128
characters per key. Each layout remembers one extension, capped at 32 merged keys.
These limits affect optimization only. Cached layouts and projections hold field
metadata. Each row owns its values. Concurrent requests can publish different
predictions safely because the parser verifies the bytes, merges check the actual
key suffix, and serialization checks layout identity.

### Paired measurements

One AWS staging c6a.8xlarge, benchmark `98a624a`, default launchers, four hardware
threads each for k6 and the gateway and eight for .NET subgraphs. Each run used
50 virtual users and 120 seconds of constant load after warmup. Both workloads
ran in both orders. All eight runs passed all response checks with no HTTP
failures or dropped iterations. Run IDs are UTC on December 22.

| Run | Query | Build | Requests/s | p50 ms | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---|---:|---:|---:|---:|---:|
| 081029 | Heavy | Main | 6,339 | 4.46 | 21.84 | 0.6224 | 1,315 |
| 083150 | Heavy | PR | 6,470 | 4.46 | 21.26 | 0.6077 | 1,315 |
| 084122 | Five products | PR | 14,632 | 1.60 | 14.57 | 0.2650 | 1,285 |
| 084905 | Five products | Main | 14,675 | 1.60 | 14.08 | 0.2647 | 1,295 |
| 085658 | Five products | Main | 14,701 | 1.59 | 14.46 | 0.2636 | 1,306 |
| 090442 | Five products | PR | 14,638 | 1.62 | 13.83 | 0.2648 | 1,316 |
| 091230 | Heavy | PR | 6,552 | 4.56 | 20.52 | 0.5995 | 1,313 |
| 092025 | Heavy | Main | 6,348 | 4.66 | 21.23 | 0.6200 | 1,323 |

Using arithmetic means of the two runs per build and workload, heavy-query
throughput rose **2.65%**, CPU per request fell **2.83%**, p50 fell 1.01% and
p95 fell **2.99%**. Peak RSS averaged 1,314 vs 1,319 MiB. The earlier prototype's
47 MiB increase did not recur. A short run on one host cannot predict long-term
memory under high operation churn.

Five-product throughput fell **0.36%**, with both comparisons slightly favoring
main. CPU per request rose 0.29% and p50 rose 0.70%. The p95 difference changed
direction (+0.50 ms and −0.62 ms), averaging 14.20 vs 14.27 ms. Monitor small
queries and memory during rollout. These closed-loop measurements do not establish
latency at a fixed arrival rate. The earlier Fusion run used the prototype.

## AWS profile after PR 145 (December 22, 2026)

Run `20261222-210516` pinned merged main `fac1dad` and benchmark `98a624a` on a
c6a.8xlarge. Four gateway threads, four k6 threads and eight subgraph threads
served the heavy query at 50 concurrent users. After 120 seconds of warm-up,
the 120-second profiled run sustained 6,392 requests/s, p50 5.16 ms and p95
19.87 ms. Gateway utilization was 98.19% and k6 utilization was 61.71%.
All checks passed with zero HTTP failures or dropped iterations. Use separate
unprofiled pairs to measure improvements. Small queries were outside this run.

### Where the samples landed

The 100 seconds from 21:12:30 UTC contained 12,730 JFR execution samples with
stacks. Leaf shares identify where Java execution was sampled. Inclusive shares
include callers and overlap. Neither measures exact elapsed time or native CPU.

- ResponseWriter appeared on 16.58% of stacks. Of all samples, 6.81% pointed to
  the list separator in `writeInner` through `JsonBuffer.write(byte)`. It appeared
  in all five 20-second windows (5.6–7.2%). Inlining and sampling bias can charge
  nearby loop work to this line. Removing a comma write cannot be assumed to save
  that amount. Integer formatting accounted for another 2.46% of leaf samples.
- JsonTreeReader leaf methods accounted for 9.28%, led by readValue (4.71%)
  and readSelectedFields (3.35%). CompactMap.indexOf fell from 6.47% in the
  December 21 profile to 5.25% here. This is a comparison of sample shares
  across hosts. Of all samples, 1.93% came from indexOf during target traversal,
  0.87% from lookup variables and 0.76% from the final type filter.
- Executor.collectEntityTargets itself accounted for 2.17%, prepare 2.26% and
  mergeIntoContext 1.32%. Reactor Core accounted for 15.26% of leaf samples,
  Netty 13.75% and Reactor Netty 2.09%. The scheduler appeared on 63.56% of
  stacks because it also calls downstream work. That figure cannot be used as
  the cost of scheduling. Reactor's InnerOperator.currentContext alone was 2.48%.
- Weighted allocation samples totaled about 174 GB. Subgraph response byte arrays
  in ByteBufMono.asByteArray led at 20.87%. Selected field arrays and maps were
  7.77% and 5.56%, raw strings 7.83% and lookup variable maps 5.13%. The 164 young
  collections paused for 181.49 ms in total (0.18% of the window), longest 1.99 ms.
  Pause time does not capture allocation bandwidth or all GC CPU costs.

### Ranked experiments

1. **Response list writing, small change.** Test a single loop that emits the
   opening bracket or separator at the start of each item, with an explicit empty
   list case. Verify nested lists, item error paths and non-null propagation.
   If an unprofiled AWS pair shows no gain, drop it. Avoid another integer cache.
2. **Entity traversal, moderate change.** Apply the final type filter as targets
   are visited and feed eligible targets directly into lookup preparation.
   Avoid building and rescanning intermediate lists. Preserve order, missing
   type behavior, nulls, skipped entities, locking and cross-member deduplication.
   Position hints and direct single-key grouping were flat in earlier AWS tests.
3. **Reactive request overhead, larger investigation.** Attribute context walks
   to concrete operators before changing the chain. Preserve timeouts, cancellation,
   tracing and context propagation. A broad transport rewrite has weak support
   from this profile. Direct-buffer parsing also needs safe lifetime management
   for raw strings retained after the subgraph response is released.

The benchmark archive contains `analysis/Costs.java` and `analysis/costs.txt`.
From the run directory, reproduce with JDK 25 using
`java analysis/Costs.java profiles/feddi-constant-31633.jfr`.

## List writing and lookup traversal (December 22, 2026)

Keep merged main. We tested each experiment independently from `fac1dad` on one
AWS c6a.8xlarge with benchmark `98a624a`. Each build ran the heavy query with
50 concurrent users for 120 measured seconds after warm-up, using four k6,
four gateway and eight subgraph threads. JFR was off. All checks passed, with
zero HTTP failures and zero dropped iterations. Gateway utilization was
98.1–98.3% and k6 utilization was 62.4–63.3%.

| Run in order | Build | Requests/s | p50 ms | p95 ms | Estimated gateway CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|---:|
| 20261222-212535 | Main `fac1dad` | 6,554 | 4.416 | 20.965 | 0.5984 | 1,311 |
| 20261222-214729 | List output `0210f16` | 6,477 | 4.525 | 20.965 | 0.6058 | 1,329 |
| 20261222-220000 | Lookup traversal `2bd27cb` | 6,462 | 4.418 | 21.397 | 0.6083 | 1,325 |

- `perf/list-output` emitted the opening bracket or separator in the item loop
  with an explicit empty case. Throughput fell 1.18% and CPU per request rose
  1.24%. P95 was unchanged. The JFR sample concentration on the separator did
  not translate to an improvement from this loop change.
- `perf/visit-lookup-targets` filtered concrete types and prepared lookup variables
  while visiting targets under the existing merge lock. This removed the temporary
  target list from lookup preparation. Throughput fell 1.40%, CPU per request
  rose 1.65% and p95 rose 2.06%.

Both branches passed engine tests and Checkstyle. The list prototype added
nested lists, empty lists and non-null item error path coverage. We stopped after
one run per build because neither improved throughput or CPU efficiency. A shared
baseline and fixed run order leave room for drift. These results do not establish
a repeatable regression. We skipped small queries and a combined build.

## AWS transport results (December 23, 2026)

These entries record the prototype. The [default HTTP transport validation](#default-http-transport-validation-december-24-2026)
of December 24 supersedes their recommendation to keep Reactor Netty as the default.

**Investigate direct Netty further before merging.** Keep main unchanged. The context change had only a 0.09% throughput lead in the second comparison. Static headers were flat overall. Neither warrants stacking yet.

All ten measurements used one staging c6a.8xlarge, benchmark `98a624a`, four k6 threads, four gateway threads, eight subgraph threads and 50 concurrent users. Each build had a 120-second warm-up and a 120-second measurement. All checks passed, with zero failed requests and no dropped iterations. JFR was off. CPU is estimated gateway CPU time per request.

| Workload and build | Requests/s | Change | Mean ms | p50 ms | p95 ms | CPU ms/request |
|---|---:|---:|---:|---:|---:|---:|
| Heavy, main `fac1dad` | 6,548 | — | 7.35 | 4.47 | 20.81 | 0.5975 |
| Heavy, context `ede73ce` | 6,587 | +0.59% | 7.31 | 4.44 | 20.69 | 0.5935 |
| Heavy, headers `5374e31` | 6,533 | −0.24% | 7.37 | 4.57 | 20.60 | 0.5989 |
| Heavy, direct `f1adba2` | 7,197 | +9.90% | 6.65 | 5.66 | 14.80 | 0.5238 |
| Five products, main | 14,684 | — | 3.30 | 1.61 | 13.89 | 0.2642 |
| Five products, direct | 17,704 | +20.57% | 2.71 | 1.37 | 9.83 | 0.2107 |

Heavy rows average two run summaries per build, including the per-run percentiles. The order was main, context, headers, direct, direct, headers, context, main. UTC run IDs with prefix `20261223-` were `084439`, `085340`, `090139`, `090926`, `091715`, `092459`, `093242`, `094027`. Five products used a single pair, main `094808` then direct `095549`. Its result needs replication before rollout. These workloads use plain HTTP subgraphs.

On the heavy query, direct Netty reduced p95 by 28.89% and estimated CPU per request by 12.35%, but **p50 increased 26.47%**. Both runs showed this tradeoff. Five-product p50 fell 14.83% and p95 fell 29.24%. Closed-loop runs complete different amounts of work. The cause of the heavy median increase is open. No fixed-rate latency claim follows from these runs.

### Recommended follow-up

1. Compare main and direct on a fresh AWS host at matched request rates below saturation. Check p50, p95, p99, error rates, dropped iterations and k6 headroom. Measure queue wait and subgraph timing to distinguish pool behavior from time in the executor.
2. Review the experimental transport before productizing it. Test idle connection races, cancellation while queued, stale sockets, reload cleanup, body limits, HTTP framing and response errors. Preserve TLS bundles, telemetry, Reactor context and custom Spring beans. Avoid blanket retries of mutations.
3. Confirm the new path with a counter in a diagnostic build. Repeat five products in reverse order and cover a realistic TLS deployment before extrapolating. The existing HTTPS fallback does not exercise direct Netty.

The host was terminated and its root volume deletion verified. No production changes were merged.

## Direct Netty latency follow-up (December 23, 2026)

[Six AWS diagnostics](18-direct-http-studies.md).
Direct improved heavy p50 at 25 concurrent users and at equal scheduled request
counts through 6,100/s. At 50 users the per-user median ranges did not overlap
(4.57–4.98 ms on main and 5.54–5.73 ms on direct). The increased wait occurs
before the first response byte. The internal cause remains open. Keep the
existing client as default and instrument the request path before promotion.

## Reviews concurrency experiment (December 23, 2026)

[Sixteen-run trace, capacity and connection-limit study](18-direct-http-studies.md#reviews-concurrency-and-the-heavy-query-median).
Direct Netty with two Reviews connections per event loop gained 10.42% throughput
and lowered p50 by 4.27% and p95 by 13.35% versus default main. Against uncapped
direct, p50 fell 24.11% and p95 rose 24.12%. Equally capped main had a 3.91%
median advantage relative to its own p50 in a single control run. Keep limits
configurable. No change to the published CPU profile or production defaults.

## Adaptive concurrency (December 23, 2026)

[Fourteen AWS measurements](18-direct-http-studies.md#adaptive-concurrency-study)
on the direct prototype. One FIFO and automatic control reached 7,330 requests/s
versus 7,271 with the fixed Reviews cap. Under an extra 4 ms service delay, the best
adaptive trial sustained 2,824/s versus 3,647 at default settings and 1,599 with the
fixed cap. Retain manual limits and plan bounded queueing. Automatic control remains
experimental. No production change.

## Managed direct HTTP validation, December 24, 2026

**Initial opt-in study.** The [subsequent default validation](#default-http-transport-validation-december-24-2026) supersedes this recommendation. Across two AWS heavy-query pairs, the direct client
served 9.0% more requests per second and used 10.4% less gateway CPU per request. The p95
fell 16.7%. The median rose 6.3% (4.07 to 4.32 ms), increasing in both pairs. On five products,
one pair showed 18.8% more throughput, 18.0% lower median latency and 18.1% lower p95.

### Implementation and limits

The built-in factory accepts `transport: direct` per plain HTTP subgraph. At this stage the default remained
`reactor`, including HTTPS and SSL bundles. Serialization, GraphQL response handling, variable
batch probes, Spring filters, request header customization and the extension interface stay shared.
The direct client keeps one FIFO per subgraph and event loop. It limits concurrent work with
`maxConnections` and waiting work with `maxPendingRequests` (256) and `pendingTimeoutMs` (1000).
These queue defaults are initial bounds selected for the opt-in. The existing overall time
budget still applies. A cancelled waiter is removed and a cancelled connect holds its slot
until it finishes. The transport never replays a POST. Operations keep their pools across
reload. Failed candidates release owned resources. Shutdown allows up to 30 seconds to drain
the active generation before requesting forced closure on its event loops.

Micrometer records active, pending and open connections, admission outcomes, queue wait,
service time, timeouts and downstream 429/503 responses. Measure both sides of the queue
before tuning. The [adaptive study](18-direct-http-studies.md#adaptive-concurrency-study)
found that automatically shrinking concurrency could starve a healthy service after a latency
change. No adaptive controller, subgraph names or workload-specific connection limits are in
the implementation.

### AWS evidence

One staging c6a.8xlarge, four k6 threads, four gateway threads and eight subgraph threads.
Benchmark `98a624a`, constant 50 users, 120 s warm-up discarded and 120 s measured.
Both builds used Reviews `maxConnections: 2` per loop. Only the candidate enabled direct HTTP
on all four subgraphs, confirmed in the logs. Each run passed all checks with zero HTTP failures
and zero dropped iterations. The two heavy pairs ran in opposite order. Values above are ratios
of arithmetic means of run summaries. CPU ms/request estimates four cores times utilization
divided by requests/s. The harness reported p99.9, not p99.

| UTC run | Workload | Build | Req/s | p50 ms | p95 ms | p99.9 ms | CPU ms/req | Peak MiB |
|---|---|---|---:|---:|---:|---:|---:|---:|
| 20261224-031724 | Heavy | main fac1dad | 6453 | 4.109 | 22.29 | 41.06 | 0.611 | 1298 |
| 20261224-032724 | Heavy | direct 41e6da7 | 7222 | 4.294 | 18.13 | 36.82 | 0.530 | 1319 |
| 20261224-033523 | Heavy | direct df7b18d | 6954 | 4.355 | 19.00 | 37.70 | 0.555 | 1311 |
| 20261224-034308 | Heavy | main fac1dad | 6550 | 4.023 | 22.25 | 41.22 | 0.600 | 1313 |
| 20261224-035055 | Five products | direct df7b18d | 17166 | 1.375 | 10.63 | 28.84 | 0.218 | 1299 |
| 20261224-035838 | Five products | main fac1dad | 14444 | 1.678 | 12.98 | 30.47 | 0.268 | 1316 |

The second candidate commit corrected the timeout duration reported on queue expiry and moved
response limit and name storage to the transport. No queue expiry appeared in these runs.
Later commits add tests and documentation. The AWS host was terminated and volume deletion verified.

### Verification and rollout

The app, integration, engine and Docker end-to-end suites recorded 2,468 passes and one
assumption skip for the optional random graph fixture writer. The engine suite reused Gradle
results. App Checkstyle passed. Focused tests with paranoid Netty leak detection covered
cancellation, overflow, expiry, stale connections, HTTP framing, response ownership, reload
and disconnects. Both clients ran the same Spring filter and batching tests. Docker end-to-end
tests used the default transport.

The heavy median rose by 0.18 and 0.33 ms while downstream CPU utilization increased from
about 92% to 93–94%. These closed-loop runs send more work as completions rise. They cannot
isolate latency at equal throughput or establish the cause of the shift. The earlier downstream
pressure evidence is consistent with the result. Before broad enablement, check matched-rate
latency, representative mixed traffic, overload and a longer reload/cancellation soak. Start
with one service. Watch queue wait, timeouts, downstream errors and the service's latency
objective. For the current default, remove direct-only queue settings, set `transport: reactor` and reload to roll back.

## Default HTTP transport validation, December 24, 2026

**Select direct HTTP/1.1 for supported plain HTTP subgraphs by default.** Keep HTTPS on
Reactor Netty. Operators can set `transport: reactor` per subgraph, remove direct-only queue
settings and reload. Selection occurs when building the definition. There is no automatic
failover or replay after a POST. Existing operations drain on their original pools.

The original direct client selected a new loop for each off-loop subscription. In the
one-connection contract test, ten concurrent requests opened eight channels and sequential
calls missed reuse. Commit `bcfcf7c` selects one managed loop for those calls per client. Both
transports now pass the same pool contract. On `c0edbd0`, 201 app unit tests, 368 Spring
integration tests and 36 Docker end-to-end tests passed. The cached engine suite recorded
1,869 passes and one assumption skip for the optional fixture writer. App Checkstyle passed.

### AWS method

New staging c6a.8xlarge, four k6, four gateway and eight subgraph hardware threads, benchmark
`98a624a`. All run IDs below have UTC prefix `20261224-`. Main is `fac1dad`. The first paced
candidate was the explicit opt-in `df7b18d`. Subsequent candidates used the automatic default
`c0edbd0`. No per-service connection tuning. Logs confirmed direct HTTP on all four subgraphs
in each accepted candidate run. Synthetic saturation changed only the benchmark harness.
The normal 50-user comparison used 120 s warm-up and 120 s measurement.

### Normal workload, 50 continuously active users

| Workload | Main → direct run | Requests/s | p50 ms | p95 ms | CPU ms/request |
|---|---|---:|---:|---:|---:|
| Heavy | 054246 → 055030 | 6538 → 7094 | 4.46 → 5.65 | 20.86 → 15.58 | 0.600 → 0.537 |
| Five products | 060602 → 055818 | 14222 → 17377 | 1.66 → 1.40 | 14.61 → 9.91 | 0.275 → 0.214 |

One pair per workload, main first for heavy, direct first for five products. All checks passed.
Heavy throughput rose 8.5%, p95 fell 25.3% and estimated CPU per request fell 10.4%.
On five products throughput rose 22.2%, p95 fell 32.1%, p50 fell 15.4% and CPU per request fell 22.0%.
**Heavy median latency rose 26.6%** at this concurrency. The earlier tuned comparison used a
Reviews limit of two on both builds. Its smaller 6.3% median penalty cannot be assumed with
default settings. CPU ms/request uses four cores times gateway utilization divided by throughput.

### Equal request budgets

Each k6 run scheduled 543,600 heavy queries using 96 workers, 36 seconds per rate. Each row
uses 30 seconds by scheduled slot, excluding five seconds at the start and one at the end.
All requests completed, with no failed checks, dropped iterations or HTTP failures. The table
shows main → direct for the two pairs in opposite orders.

| Main → direct run | Scheduled/s | HTTP p50 ms | HTTP p95 ms | HTTP p99 ms | Start delay p95 ms | Scheduled to finish p95 ms |
|---|---:|---:|---:|---:|---:|---:|
| 041046 → 042031 | 3500 | 1.29 → 1.21 | 3.83 → 3.88 | 8.23 → 8.67 | 2.43 → 2.57 | 6.71 → 6.86 |
| 051932 → 050939 | 3500 | 1.30 → 1.22 | 3.76 → 3.54 | 7.89 → 7.82 | 2.43 → 2.29 | 6.57 → 6.29 |
| 041046 → 042031 | 5500 | 3.77 → 2.63 | 15.45 → 13.23 | 27.94 → 24.94 | 12.27 → 12.18 | 25.64 → 23.82 |
| 051932 → 050939 | 5500 | 3.52 → 2.70 | 13.82 → 12.43 | 23.51 → 22.80 | 11.09 → 10.55 | 22.73 → 21.64 |
| 041046 → 042031 | 6100 | 6.32 → 3.80 | 26.18 → 17.62 | 38.58 → 30.73 | 43.43 → 14.90 | 60.66 → 29.49 |
| 051932 → 050939 | 6100 | 5.81 → 3.99 | 21.62 → 16.99 | 33.17 → 28.23 | 14.07 → 22.43 | 30.80 → 36.02 |

Median HTTP latency improved at all three rates in both orders. The strongest evidence for
tail improvement is at 5,500/s. Workers can catch up in bursts. At 6,100/s, scheduled-to-finish
p95 changed direction on repeat, so avoid a general tail claim at this rate.

### Sustained saturation and recovery

Runs 044221 (main) and 045605 (default), 279 s warm-up and 279 s measured. Each stage
used constant users. The harness allowed three seconds between stages. In the constrained
stage only, a Reviews middleware accepted up to four simultaneous calls across the service
and alternated 429 and 503 for excess calls. The gateway returned HTTP 200 GraphQL responses
containing subgraph errors. Count those requests once as refusals even if they have multiple
errors. A refusal requires a Reviews SUBGRAPH_ERROR ending in 429 or 503. Only those errors
and dependent non-null errors are allowed together. Count successful responses separately.
There were zero unexpected errors or dropped iterations. The initial 042816 diagnostic failed
its stricter message check and is excluded from comparisons.

| Stage | Users | Seconds | Total/s | Successful/s | Refused | Success p50 ms | Success p95 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| Healthy | 25 | 30 | 5304 → 5586 | 5304 → 5586 | 0% | 3.44 → 3.18 | 9.35 → 9.10 |
| Busy | 160 | 100 | 5831 → 6295 | 5831 → 6295 | 0% | 19.62 → 16.63 | 53.68 → 45.52 |
| Constrained | 50 | 100 | 5892 → 6520 | 4555 → 4524 | 22.69% → 30.61% | 5.39 → 5.08 | 21.48 → 18.49 |
| Recovery | 25 | 40 | 5803 → 6115 | 5803 → 6115 | 0% | 3.38 → 3.24 | 7.88 → 6.87 |

The first five seconds of recovery had zero errors on both builds. k6 averaged about 94%
of its assigned CPU on direct during the busy interval, limiting capacity conclusions.
The constrained workload completed 0.7% fewer successful requests per second on direct
while submitting 10.7% more. Faster failures can increase demand in closed-loop traffic.

### Equal request budgets with Reviews rejecting excess calls

Runs 052715 (main) and 053500 (default) used the same client pacing as above and the same
four-call limit. Both completed all 543,600 slots. No unexpected failures occurred.

| Scheduled/s | Successful/s by scheduled slot | Refused | Success p95 ms | Start delay p95 ms |
|---|---:|---:|---:|---:|
| 3500 | 3332 → 3326 | 4.80% → 4.98% | 4.48 → 4.66 | 4.00 → 4.57 |
| 5500 | 4238 → 4262 | 22.94% → 22.50% | 21.16 → 17.44 | 24.55 → 14.91 |
| 6100 | 4576 → 4379 | 24.98% → 28.22% | 36.09 → 19.74 | 1133.30 → 18.95 |

The refusal gap narrowed at 3,500 and 5,500/s. The generator fell far behind schedule on main
at 6,100/s. That row cannot establish comparable arrival rates. This single pair supports
load sensitivity and does not establish an exact cause.

### Operational decision

Keep downstream capacity enforcement at the service. Gateway queue bounds and deadlines
protect local resources. The per-loop connection setting cannot guarantee a shared service
budget across all workers and replicas. Do not apply a workload-specific cap globally.
Canary the default against representative traffic. Track successful throughput, p50, p95,
queue wait, timeouts and downstream refusals against local objectives. Roll back affected
subgraphs on a breach. A mixed-workload isolation test and a long soak are still needed
before making broader reliability claims.

## PR 146 versus Fusion Native AOT, December 24, 2026

[PR 146](https://github.com/feddi-dev/feddi-gateway/pull/146) at `54e9e4f` served **10.5% more requests/s at constant load** and **16.5% more during burst** than Fusion 16.8.2 .NET 11 Native AOT. Throughput was effectively tied with 4 ms of simulated delay per subgraph request. Fusion had substantially lower memory use and better p99.9 under constant and burst load.

### Same-host measurements

Each cell shows feddi / Fusion. Values are arithmetic means of two per-run summaries in opposite orders. Latencies are milliseconds and peak RSS is MiB. Percentages use unrounded values.

| Scenario | Requests/s | feddi difference | p50 | p95 | p99.9 | Peak RSS |
|---|---:|---:|---:|---:|---:|---:|
| Constant, 50 users | 7,205 / 6,523 | +10.5% | 5.62 / 6.53 | 15.00 / 14.95 | 32.71 / 30.44 | 1,351 / 70 |
| Constant, 4 ms delay | 2,427 / 2,418 | +0.4% | 19.90 / 19.91 | 23.74 / 24.09 | 30.55 / 32.12 | 1,303 / 72 |
| Burst, 50 to 500 users and back | 6,814 / 5,847 | +16.5% | 25.95 / 35.40 | 88.22 / 89.80 | 170.84 / 146.93 | 1,433 / 128 |

At constant load, estimated gateway CPU per request was 0.529 vs 0.582 ms (−9.2%). During burst it was 0.553 vs 0.647 ms (−14.4%). Estimates use the mean utilization of four gateway hardware threads divided by request rate. Constant-load p95 differed by 0.06 ms. The burst p99.9 difference favored Fusion in both runs, though its magnitude varied.

### Run record

| UTC session | Gateway order | Constant req/s | Delayed req/s | Burst req/s |
|---|---|---:|---:|---:|
| 20261224-063523 | feddi then Fusion | 7,185 / 6,523 | 2,427 / 2,418 | 6,824 / 5,836 |
| 20261224-071926 | Fusion then feddi | 7,225 / 6,522 | 2,427 / 2,417 | Build failed before measurement |
| 20261224-075212 | Fusion then feddi | — | — | 6,803 / 5,858 |

The run table keeps feddi first in each numeric cell. The second session completed both constant scenarios before a Fusion AOT build failed. Only the missing burst pair was retried. All 12 measured runs passed checks with zero HTTP failures and zero dropped iterations. Logs confirmed direct HTTP for all four feddi subgraphs. The runner verified the feddi SHA, Fusion version, native executable and CPU assignments.

### Scope

- One AWS staging c6a.8xlarge, AMD EPYC 7R13. Each gateway ran separately on the same four hardware threads. k6 had four, subgraphs eight, system processes two. Sibling threads stayed together.
- [ChilliCream benchmark revision 98a624a](https://github.com/ChilliCream/graphql-federation-benchmarks/tree/98a624a1965ea2da0066766b327b58dd6998a534), standard heavy query and .NET 10.0.16 HotChocolate 16.8.0 subgraphs. feddi used JDK 25.0.5 with launcher defaults. Fusion used .NET 11.0.0-rc.3.26522.148 Native AOT. No profiling or custom connection limits.
- Each constant measurement ran for 120 s after a discarded 120 s warm-up. Each burst ran for 60 s after a discarded 60 s warm-up.
- [ChilliCream's published methodology](https://chillicream.com/blog/2026-12-07-fusion-16-8) uses dedicated physical machines, temperature control and five measured runs. Our AWS host exposed no temperature readings and the harness used its 90 s cooldown timeout. Two measurements per scenario support a comparison on this host. Small differences and extreme percentiles need caution.

## Outbound Spring integrations, December 24, 2026

Two same-host AWS pairs compared the default gateway with PR 146. The stacked default
handled 7,144 and 7,179 requests/s. The baseline varied more between runs. The p95
difference changed direction when the order reversed, so these results establish
neither a repeatable regression nor a speedup.

| Run (UTC Dec 25) | Build | Requests/s | p50 ms | p95 ms | p99.9 ms | Gateway CPU ms/request |
|---|---|---:|---:|---:|---:|---:|
| 043804 | PR 146 `1737c00` | 7,141 | 5.71 | 14.93 | 34.38 | 0.530 |
| 044802 | Default `33358a2` | 7,144 | 5.65 | 15.28 | 33.63 | 0.533 |
| 052500 | Enabled `a08c1ac` | 5,854 | 4.47 | 24.38 | 44.38 | 0.677 |
| 053340 | Default `c888274` | 7,179 | 5.61 | 15.19 | 35.02 | 0.527 |
| 054233 | PR 146 `1737c00` | 6,917 | 5.54 | 16.79 | 35.97 | 0.558 |
| 055208 | Enabled `c888274` | 5,889 | 4.43 | 24.31 | 44.26 | 0.673 |

On the same final commit, enabling the integrations reduced throughput by 18.0%,
increased p95 by 60.1% and increased gateway CPU time per request by 27.7%. Gateway CPU
averaged 99.1% with the integrations enabled. Median latency fell while tail latency rose.
Keep the integrations opt-in. To isolate the cost, measure a pass-through filter, then
observation and the breaker individually before changing the implementation.

### Scope and validation

- One staging c6a.8xlarge. Four hardware threads each for the gateway and k6, eight for
  subgraphs and two for system processes. The pinned [benchmark](https://github.com/ChilliCream/graphql-federation-benchmarks/tree/98a624a1965ea2da0066766b327b58dd6998a534)
  ran the constant heavy query against .NET subgraphs with a discarded 120 s warm-up
  and a 120 s measurement. No Fusion rerun. The installer fetched each SHA from a
  private snapshot. All builds used checksum-verified Temurin 25.0.5.1 from the official
  release after the Adoptium redirect returned HTTP 403 on attempt 043250.
- All reported samples used direct HTTP for four subgraphs, passed all checks, and
  had zero HTTP failures and zero dropped iterations. CPU time per request is four
  threads times average gateway utilization divided by requests/s.
- Default builds have no filter beans. The follow-up changes between the two default
  builds affect optional integrations. Enabled builds included Micrometer observations,
  OpenTelemetry with 10% sampling and span export disabled, reactive Spring Cloud
  CircuitBreaker with Resilience4j, and the OAuth2 filter with an unmapped registration.
  The workload uses HTTP. It cannot measure HTTPS token acquisition or refresh. The
  comparison also cannot attribute costs to individual filters.
- Rejected run 045701 had 35,038 failed k6 checks despite zero HTTP failures. The
  gateway log showed the additional Spring Cloud bulkhead rejecting Reviews calls.
  Commit `a08c1ac` leaves concurrency and timeouts to the gateway by default. A regression
  test holds 50 calls open together. Run 052500 passed but logged six failed background
  metric exports. Commit `c888274` excludes the extra OTLP metrics registry from the
  tracing starter and keeps Prometheus.
  The final enabled run recorded no bulkhead or exporter errors.

## Spring integration costs, December 25, 2026

With the optional integrations enabled, the optimized gateway processed **9.1% more
requests/s** and used **9.0% less CPU per request** than `c888274` in the 75 s
comparison. p95 fell **12.0%**. Median latency rose from 4.55 to 4.62 ms.

### Where the time went

Run `070441` screened one configuration at a time on `c888274`. All times are in ms.
The pass-through case uses the OAuth2 filter with no matching subgraph.

| Configuration | Requests/s | Change vs default | p95 | CPU ms/request |
|---|---:|---:|---:|---:|
| Default | 7,021 | — | 15.52 | 0.535 |
| Pass-through | 6,764 | −3.7% | 17.27 | 0.559 |
| Observation | 6,583 | −6.2% | 19.06 | 0.581 |
| Spring Cloud CircuitBreaker | 6,437 | −8.3% | 20.40 | 0.603 |
| Observation and tracing | 6,186 | −11.9% | 21.38 | 0.632 |
| All integrations | 5,842 | −16.8% | 24.19 | 0.676 |

Each enabled case pays some of the same filter and transport costs. Adding the
percentages would count that work more than once. The combined loss was close to the
18.0% measured on December 24. Reducing trace sampling from 10% to zero in run
`072957` reached 6,265 requests/s and 21.47 ms p95 with observation and tracing.
That small throughput difference across runs gave us little reason to change sampling.

A separate combined JFR recording yielded 5,427 execution samples in the last 45 s.
Breaker factory creation appeared in 4.63% of stacks, header application in 3.00%
and Micrometer thread-local restoration in 2.52%. These inclusive counts overlap.
All 137 restoration samples passed through Reactor's `handle` operator.

### Changes kept

1. `5d8a7af` builds the filter chain once per client, keeps replay protection per call,
   copies request bytes only when a filter reads them and avoids redundant header copies.
2. `be3b359` reuses up to 256 Spring Cloud breaker wrappers, keyed by subgraph name.
   A Spring Cloud refresh invalidates the cache. The provider still owns circuit state.
3. `3ae4614` removes a pass-through handler and uses `map` for response decoding,
   avoiding thread-local restoration around internal handlers. Reactor context remains
   available to filters.

| Run | Enabled build | Requests/s | p50 | p95 | CPU ms/request |
|---|---|---:|---:|---:|---:|
| 072957 | Original | 5,809 | 4.62 | 24.14 | 0.680 |
| 072957 | Chain and copies | 5,954 | 4.54 | 23.73 | 0.663 |
| 072957 | Plus breaker reuse | 6,132 | 4.67 | 22.51 | 0.639 |
| 083302 | Original | 5,808 | 4.55 | 24.32 | 0.679 |
| 083302 | Chain, copies and breaker reuse | 6,113 | 4.44 | 23.28 | 0.646 |
| 083302 | All three changes | 6,335 | 4.62 | 21.39 | 0.618 |

The first two changes together improved throughput by 5.6% and 5.3% in the two
comparisons. The last step also included cache invalidation on refresh. No refresh
was triggered during measurement. Per-mode build logs identify the private snapshots
`9eafb2c`, `cfcd44b` and `0a1c699` respectively. The latter matches the production
sources through `3ae4614`. The batch metadata alone identifies only the starting ref.

### Remaining cost

Run `084834` compared the same optimized source with and without the optional integrations.

| Build | Requests/s | p50 | p95 | p99.9 | CPU ms/request |
|---|---:|---:|---:|---:|---:|
| Default | 7,036 | 5.66 | 15.66 | 35.18 | 0.538 |
| All integrations | 6,290 | 4.51 | 21.98 | 41.38 | 0.626 |

Throughput fell 10.6%, CPU time per request rose 16.4% and p95 rose 40.4%.
Keep the integrations opt-in. At 50 continuous users the gateway averaged 95% CPU
by default and 98% with integrations. The faster median and slower tail describe
this near-saturated workload. They do not establish latency at equal request rates.

### Measurement scope

- One staging c6a.8xlarge with four hardware threads each for the gateway and k6,
  eight for the subgraphs and two for system processes. Same benchmark at `98a624a`
  and Temurin 25.0.5.1 as December 24. Constant heavy query, 50 users, direct HTTP
  to four .NET subgraphs without injected latency. No Fusion rerun.
- Run IDs are UTC on December 25. Screening used 45 s each for warm-up and measurement.
  Confirmation and the final comparison used 75 s each. Warm-up was discarded and
  cooldown capped at 5 s. Each row is a single measurement. Treat small differences
  as directional. All checks passed, with zero HTTP failures, dropped iterations or
  logged gateway errors.
- The combined configuration enabled Micrometer observations, OpenTelemetry tracing
  with 10% sampling and export disabled, Spring Cloud reactive CircuitBreaker with
  Resilience4j and the OAuth2 filter with an unmapped registration. Spring Cloud's
  extra bulkhead and time limiter were disabled. HTTPS token acquisition, token
  refresh and span export costs remain unmeasured.

### Spring integration validation

Local correctness tests on December 25 exposed six simultaneous token renewals for
one registration during a burst of 50 requests. Commit `67a98f1` shares the pending
Spring Security authorization per registration. The HTTPS fixture returns a short-lived
token inside Spring Security's renewal window. All 50 requests received the same renewed
token and the server saw two grants total, including the initial one. Separate tests
cover failure, cancellation and retry.

The breaker test starts 50 concurrent calls, completes all with HTTP 503 and checks
that 500 subsequent requests never reach the downstream chain. It advances the provider
to half-open explicitly, verifies that failed calls reopen the circuit, then confirms
that healthy calls restore traffic. The combined Spring test uses the direct transport
and checks that the client span received by a real OTLP collector matches the trace
and span IDs sent to the HTTP subgraph. OAuth2 is unmapped in that test.

These tests exercise correctness. The AWS results above still exclude token grants
and trace export. No new performance measurement was taken for the renewal fix.
