# Closing the gap to Fusion 16.7 (analysis)

Since HotChocolate 16.7.0 (2026-10-24), ChilliCream's Fusion federation gateway leads the benchmark again. These
notes cover what Fusion changed, where feddi spends its CPU and memory, and what to change, for the five topics:
I/O threads, response framing, subgraph response parsing, fan-out copies and memory.

## Published results (run #460, feddi `56ea3bf`)

| Mode | fusion-net-11 (16.7.3) | feddi | Gap | Gateway CPU per 1,000 req/s: Fusion / feddi |
|:--|--:|--:|--:|--:|
| constant | 5,017 | 4,137 | −18% | 16.9% / 20.8% |
| burst | 4,725 | 4,150 | −12% | 18.1% / 21.5% |
| constant-latency | 3,428 | 3,283 | −4% | 17.0% / 20.2% |

Peak RSS: Fusion 390 MB, feddi 2,294 MB. The results table now also has a "Memory per Request" column: 116 KB
against 715 KB.

Neither gateway uses its 4 cores fully (85–90%) with 50 VUs, so the subgraphs (and k6) are part of the
response time. Per request, feddi uses about **20% more gateway CPU** than Fusion. Its subgraph traffic is about
the same: entity reuse and step merging are in place, with 8 subgraph calls per request.

## What Fusion changed

- **16.7.0**: request-scoped entity reuse (#10606, #10653, #10661); duplicate lookup targets completed once,
  copied into the others and kept as cursors (#10612–#10614; 324 targets, 7 distinct variable sets in the
  benchmark query); a vectorized JSON tokenizer for subgraph responses that writes into a flat row table
  (#10635, #10644; parsing was about 10% of its CPU); a minimized result writer straight into Kestrel's pipe
  (#10617, #10624); HTTP clients shared across requests (#10609); compact operation text (#10604).
- **16.7.2**: Content-Length instead of chunked encoding (#10700, +4.2%), larger response chunks (#10690),
  faster value completion (#10696), subgraph calls without nested async iterators (#10707), recycled per-request
  arrays (#10711), no HttpClient timeout timer per subgraph call (#10712), pooled timeout tokens (#10713).
- **Benchmark config** (`a272552`, 2026-10-27): `UnsafePreferInlineScheduling` and
  `DOTNET_SYSTEM_NET_SOCKETS_INLINE_COMPLETIONS=1`, which run requests on the socket thread with no thread-pool
  hop. Fusion also runs with `disableDefaultSecurity: true` (no default request limits).

## Where feddi's CPU goes

JFR from our AWS run `20261023-151301` (constant mode, feddi `673256d`, ParallelGC with 2 GB), 83k execution
samples. Each sample is attributed to the innermost frame that matches an area:

| Area | Share |
|:--|--:|
| Reactor operators (step scheduling 8.5%, rest in server/client pipelines) | 22.6% |
| Subgraph response parsing (`JsonTreeReader`) | 12.7% |
| Response writing (`ResponseWriter`, `JsonBuffer`) | 12.4% |
| Executor, other | 11.6% |
| Entity targets and variables (`collectEntityTargets`, `RequirementReader`) | 8.5% |
| Merge and copies (`deepMerge`, `fanOut`, `ResultCopies`) | 6.2% |
| Spring WebFlux | 6.8% |
| Netty (server codec, client, epoll) | ~11% |
| Subgraph body aggregation and copy | 3.0% |
| Parse/plan cache lookups, metrics, Jackson request body | ~5% |

Allocation (JFR allocation pressure): the response `JsonBuffer` **19%**, `ByteBufMono.asByteArray` (subgraph
bodies) **16%**, `CompactMap` **13%**, `JsonTreeReader` values and objects ~7%, the executor's per-entity
objects and immutable-collection iterators most of the rest. 621 young collections of the 1 GB young generation
in about 360 s at ~3,700 req/s: roughly **400 KB allocated per request**. Fusion reports ~30 KB.

## The five topics

### 1. I/O threads

**State:** feddi already works like Fusion's new inline scheduling. There is no `publishOn` or `subscribeOn` on
the request path; requests and subgraph calls run on Reactor Netty's event loops (native epoll, 4 workers with the
gateway pinned to 4 cores), and server and client share them.

**To do:**
- Replace `Mono.timeout` in `TimeoutAwareSubgraphClient`. It schedules a task on `Schedulers.parallel()` for
  every subgraph call and disposes it afterwards: a cross-thread hop twice per call
  (`Schedulers.directSchedule`, `SchedulerTask.dispose` in the profile). Instead, use one timer per request on
  the channel's event loop, or Reactor Netty's `responseTimeout`. This is the equivalent of Fusion #10712.
- Reduce Reactor operators per step in `StepScheduler`, which builds Mono chains per step: 8.5%.
- Measure: io_uring transport (Netty 4.2) against epoll, and 2 against 4 event loops.

### 2. Response framing

**State:** already right. Spring's `EncoderHttpMessageWriter` sets Content-Length for a `Mono<DataBuffer>`
(checked in spring-web 7.0.9), and the body goes out as one buffer.

**To do:** write the response straight into a pooled Netty buffer (from the response's buffer factory) instead
of a new `JsonBuffer` byte array of about 100 KB per request: 19% of all allocation. `JsonBuffer`'s undo
(`reset(position)`) maps onto the writer index.

**Done:** `ResponseWriter` writes into one scratch buffer per platform thread (kept up to 1 MB) and hands the
bytes to a `Sink`; the controller copies them into a buffer from the response's buffer factory (pooled and direct
with Netty), which Netty releases after the write. Same number of copies as before (Netty copied the wrapped heap
array into a direct buffer), no per-request array. Writing straight into the Netty buffer would also save that
copy, but needs `JsonBuffer` on top of `ByteBuf`; left for later.

### 3. Subgraph response parsing

**State:** 12.7% CPU plus 3% aggregation. `asByteArray` copies each body into a new byte array (16% of
allocation), and `JsonTreeReader` builds a `CompactMap`/`RawString` tree (about 20% of allocation).

**To do, in order of effort:**
1. Rent the body arrays from a request-scoped pool and return them once the response is written: `RawString`s
   point into them until then.
2. Profile `readObject` and `skipString` at line level: key interning, `Integer.valueOf` (3.3% self time,
   from boxing small numbers), and growing arrays (`ArrayList.grow` 1.6%).
3. Larger change: a flat token table like Fusion's MetaDb instead of a tree of maps. Merge and the response
   writer would then read rows. Only worth it if 1 and 2 don't close the gap.

### 4. Fan-out copies and entity targets

**State:** 6.2% merge/copies and 8.5% entity targets and variables. `ResultCopies.forMerge` deep-copies a
lookup result for every additional step whose positions it fills (unless it holds only leaves).
`collectEntityTargets` walks the response from the root for every step. `RequirementReader` builds a variables
map per entity before deduplication.

**To do:**
- Key unique entities on the raw key values (as `RawString` bytes) before building variable maps, as in
  Fusion #10614.
- Share the walks to entity positions across the steps of a request while the response's shape doesn't change,
  as in Fusion #10706.
- Copy only what later steps write into. The plan knows which steps merge below a position, so a result whose
  positions get no later merge can be shared without a copy.

### 5. Memory

**State:** the launcher's ParallelGC with `-Xms2g -Xmx2g -Xmn1g -XX:+AlwaysPreTouch` gives a fixed RSS of about
2.3 GB, whatever the load. Pause time is negligible: 1.5 ms median, 0.3% of the time.

**To do:**
- Measure smaller heaps on AWS (constant and burst): `-Xms512m -Xmx512m -Xmn384m`, with and without
  `AlwaysPreTouch`. With ~400 KB per request, a 384 MB young generation still fills only about every 0.25 s.
- Topics 2 and 3 cut allocation by roughly half, which allows a smaller heap again.
- Change the launcher default only with measurements (release note: heap default).

## AWS measurements

`scripts/bench.sh` in `feddi-repo/load-testing/feddi-gateway-benchmark-infra`. `remote/run-benchmark.sh` has
been adapted to the benchmark's folder rename (`composite-schema` → `graphql-federation`). It now builds Fusion
like the published `fusion-net-11` row (.NET 11 JIT, stable packages).

1. Baseline: `--gateways feddi,fusion --runs 5`, all modes, with feddi `main`. This gives the gap on our machine.
2. Memory: `--gateways feddi --modes constant,burst --jvm-opts "…"` with the heap variants from topic 5.
3. Profile: `--profile` with the current `main` (the profile above is from before the last merges).
4. After each change: A/B against the baseline with `--feddi-ref`.

## Results on AWS

Baseline `20261031-040947` (feddi `main` `0e736fd`, Fusion as the published `fusion-net-11`), 5 runs, median req/s:

| Mode | feddi `main` | fixes 1+2 (`a953dfd`) | Fusion | feddi / Fusion after |
|:--|--:|--:|--:|--:|
| constant | 3,902 | 3,943 | 4,720 | 0.84 |
| constant-latency | 1,696 | 1,696 | 2,034 | 0.83 |
| burst | 4,043 | 4,128 | 4,379 | 0.94 |

- Fixes 1 and 2 together: +1% constant, +2% burst, no change with latency (there the subgraphs' 4 ms set the pace).
- feddi's constant mode swings between two levels from run to run (3,700–3,900 and 4,200–4,400, CV 7.6% in both
  runs); Fusion's runs vary by 0.3%. Its median moves with how many runs land on each level, so constant-mode
  differences under ~5% are not measurable this way. Burst is the cleaner signal.
- Constant-latency is much lower than in the published run for both gateways (1,696 / 2,034 against 3,283 / 3,428),
  and the gap is larger there.

### Experiments of 2026-10-31

Each change on its own branch from `main` (or as JVM options on `main`), 3 runs, feddi only, against the baseline
above; benchmark repo pinned to `d55521e` (the baseline's). Profile of `main`: run `20261031-071502`.

| Experiment | Run | constant | constant-latency | burst (CV) | Result |
|:--|:--|--:|--:|--:|:--|
| baseline `main` (5 runs) | `040947` | 3,902 | 1,696 | 4,043 (1.6%) | |
| fixes 1+2 (5 runs) | `053442` | 3,943 | 1,696 | 4,128 (2.1%) | +2% burst |
| `-XX:+UseCompactObjectHeaders` | `072914` | 3,950 | 1,693 | 4,102 (0.1%) | +1.5% burst |
| unboxed path indices in `ResponseWriter` (`perf/exp-writer-path`) | `080922` | 4,117 | 1,693 | 4,086 (0.8%) | +1% burst |
| 8 event loops (`-Dreactor.netty.ioWorkerCount=8`) | `084835` | 4,236 (CV 0.5%) | 1,722 | 3,936 (1.5%) | constant stable, burst −2.6% |
| requirements as arrays (`perf/exp-requirement-arrays`) | `092741` | 4,070 | 1,695 | 4,068 (0.5%) | noise |
| **per-event-loop subgraph pools** (`perf/exp-loop-pools`) | `100643` | **4,547** (CV 0.2%) | 1,685 | 4,062 (0.2%) | **constant +16.5%** |
| exact-size objects with shared key arrays (`perf/exp-shared-keys`) | `104546` | 3,651 | 1,680 | 3,965 (1.0%) | worse, dropped |
| Spring server observations off (`-Dmanagement.observations.enable.http.server.requests=false`) | `120351` | 4,345 (CV 4.4%) | 1,699 | 4,085 (0.9%) | +1% burst |
| 512 MB heap (`-Xms512m -Xmx512m -Xmn384m`) | `155143` | 2,512 | 1,561 | 2,450 (0.3%) | −39% burst, keep 2 GB |
| **combined** (`perf/exp-combined`: fixes 1+2, path indices, requirement arrays, loop pools) | `112454` | **4,589** (CV 0.3%) | 1,713 | **4,154** (0.1%) | **0.97 / 0.84 / 0.95 of Fusion** |
| combined + compact object headers + server observations off | `163445` | **4,658** (CV 0.2%) | 1,703 | **4,265** (0.3%) | +1.5% constant, +2.7% burst; **0.99 / 0.84 / 0.97 of Fusion** |
| + functional `/graphql` endpoint (`perf/exp-functional-endpoint`) | `175754` | **4,757** (CV 0.3%) | 1,729 | **4,358** (0.3%) | +2.1% constant, +2.2% burst; **1.01 / 0.85 / 1.00 of Fusion** |
| + `batching: alias` for every subgraph (`perf/exp-alias`, `-Dfeddi.experiment.batching=alias`) | `201800` | 4,000 (CV 2.3%) | 1,685 | 3,962 (1.0%) | **worse**: −16% constant, −9% burst |
| `batching: alias` with exact copies (no padding, `-Dfeddi.experiment.exactAliasCopies=true`, 2 runs) | `214540` | 4,771 (CV 0.0%) | **1,796** | 4,342 (0.2%) | level in constant and burst, **+3.9% constant-latency** |
| exact-size subgraph response arrays (`perf/exp-content-length`) | `221547` | 4,765 (CV 0.3%) | 1,741 | 4,333 (0.3%) | noise (+0.2% / +0.7% / −0.6%), not merged |
| alias, exact copies, lookups to one subgraph in a round merged (`perf/exp-alias-merge`) | `225500` | 4,588 (CV 2.0%) | **1,918** | 4,287 (0.2%) | against exact-copies alias: −3.8% constant, **+6.8% constant-latency**, −1.3% burst |
| larger young generation (`-Xms3g -Xmx3g -Xmn2g` instead of 2g / 1g) | `233401` | 4,692 (CV 0.5%) | 1,747 | 4,314 (0.2%) | against `175754`: −1.4% / +1.0% / −1.0%, noise, kept at 2g / 1g |
| entities grouped by an array of their requirement values (`perf/exp-entity-key`) | `060956` | 4,567 (CV 0.6%) | 1,734 | 4,185 (0.7%) | **worse** against the fresh baseline `065724` (4,757 / 1,764 / 4,404): −4.0% / −1.7% / −5.0%, dropped |
| Netty buffer checks off (`-Dio.netty.buffer.checkAccessible=false -Dio.netty.buffer.checkBounds=false`) | `20261101-090624` | 4,798 (CV 0.6%) | 1,726 | 4,430 (0.1%) | against `065724`: +0.9% / −2.2% / +0.6%, noise |
| transparent huge pages (`-XX:+UseTransparentHugePages`) | `20261101-094740` | **4,840** (CV 0.5%) | 1,733 (2.0%) | 4,438 (0.5%) | +1.7% / −1.8% / +0.8%; not confirmed by the second run |
| transparent huge pages, second run (THP mode `madvise`, so the option takes effect) | `20261101-190128` | 4,776 (CV 0.3%) | 1,760 | 4,353 (0.2%) | +0.4% / −0.2% / −1.2%, noise; not a default |
| Netty leak detection off (`-Dio.netty.leakDetection.level=disabled`) | `20261101-102717` | 4,772 (CV 0.2%) | 1,761 | 4,372 (0.5%) | +0.3% / −0.2% / −0.7%, noise |
| more inlining (`-XX:MaxInlineLevel=25 -XX:FreqInlineSize=500`) | `20261101-110659` | 4,816 (CV 0.3%) | 1,760 | 4,400 (0.2%) | +1.2% / −0.2% / −0.1%, noise |
| one operator each for the subgraph call's timeout and its timing (`perf/exp-fewer-operators` `abc8ef5`, 2 runs) | `20261101-204635` | 4,803 (CV 0.6%) | 1,746 | 4,394 (0.0%) | +1.0% / −1.0% / −0.2%, noise |
| + a lookup's call to its step result in one operator (`512df78`, 2 runs) | `20261101-211711` | 4,748 (CV 0.5%) | 1,728 | 4,366 (0.1%) | −0.2% / −2.0% / −0.9%, noise; both dropped |

- **Why constant mode swung:** within each baseline run, throughput followed the gateway's CPU use (3,760 at 76%,
  4,430 at 94%), and so did the subgraphs' and k6's: the gateway was waiting, not saturated. A subgraph response is
  read on the event loop that owns its connection, and the shared pool hands out connections of any loop, so the
  loops that happened to own most connections did most of the work. Eight loops on four CPUs smooth this out (at
  a cost in burst); a pool per event loop removes it: the response is read on the loop of the request, and server
  connections are spread round-robin. The gateway then uses 95–96% of its cores in every run.
- **Launcher default:** `-XX:+UseCompactObjectHeaders` is now one of the launcher's JVM options (release
  note); server request observations stay on in feddi and are switched off only in the benchmark's `start.sh`.
- **Functional endpoint:** WebFlux stays (server settings, filters, TLS, HTTP/2); the annotated controller's
  argument resolution and Spring's Jackson decoder (about 3.5% of CPU in the profile of `main`) are gone. The
  body is read through the server's codecs (same size limit) and parsed with Jackson. `Accept` is no longer
  checked (no 406).
- **Release note (loop pools):** `maxConnections` applies per event loop (up to loops × `maxConnections`
  connections per subgraph).
- **Shared key arrays** made parsing allocate less but cost more later: parsed objects get further fields when
  results are merged into them, so exact-size arrays grow and shared keys are copied after all.
- **Constant-latency** (subgraphs answer after 4 ms): both gateways have the same minimum (12 ms), feddi's median
  is 4.4 ms higher (28.8 against 23.6 ms) at 0.75 ms of gateway CPU per request. The plan has two branches of four
  subgraph rounds each, steps start when their own dependencies are done, and Fusion's plan is not deeper. Open:
  trace the call times of one request to see where the time goes.
- **Constant-latency trace** (`perf/exp-trace`, runs `20261031-191737` and `-192915`, every 50th request): of
  25.9 ms inside the gateway (first web filter to response written), 25.7 ms are subgraph calls; the gateway's own
  work is under 0.3 ms (handler 0.03, connection acquire and response read ~0.01–0.1 per call, no gap between a call
  and the calls depending on it). k6 measures ~2 ms more (before the first filter or on the network). Round 1
  (accounts, products) takes ~9 ms, round 2 ~15 ms (the two reviews calls). Epoll is used (`reactor-http-epoll-*`).
- **Subgraph traffic, Fusion against feddi** (3 s tcpdump on the subgraph ports in the measured run, `194212` and
  `194953`):

  | | Fusion | feddi |
  |:--|:--|:--|
  | requests per query | 4: one per subgraph | 5: reviews twice (by user ×6, by product ×5) |
  | lookups | one operation per subgraph with aliased fields and own variables per entity, reviews' two lookups merged | `batching: variables`, JSONL responses |
  | connections per subgraph | 50 | 50 (reviews 100) |
  | accounts / products, same query, median to first response byte | 6.4 / 6.5 ms | 8.5 / 8.4 ms |
  | inventory median | 9.3 ms | 10.1 ms (p90 24.3 against 13.1) |

  The same simple queries are answered ~2 ms slower for feddi, so the subgraphs are busier: HotChocolate executes
  a variable batch as one operation per variable set (11 for reviews per query) against one aliased operation.
  Next: measure `batching: alias`, then merging the lookups of one subgraph in the same round into one request.
- **`batching: alias` measured worse** (`201800`, results correct, k6 checks 100%): −16% constant, −9% burst,
  −2.5% constant-latency against `variables`. Likely cause, not yet verified: feddi rounds the aliased copies up to
  a power of two by repeating the last entity (5 → 8, 6 → 8), so inventory and reviews resolve 8 copies instead of
  5 and 6, and the gateway parses the larger responses; Fusion sends exactly one copy per entity.
- **Without the padding** (`214540`) alias is level with `variables` in constant and burst and 3.9% faster in
  constant-latency (1,796 against 1,729): the padding cost the loss, and one aliased operation is answered faster
  than a variable batch. Next: merge the lookups to one subgraph in the same round into one request, like Fusion.
  (Reviews' wire latency is not measured: the parser mispairs its large chunked responses.)
- **Merged lookups** (`225500`): one reviews request per round instead of two, like Fusion. Constant-latency
  rises to 1,918 (0.94 of Fusion's 2,034, from 0.85 with `variables`), but constant drops to 4,588 (CV 2.0%) and
  burst to 4,287: the merged request waits for the slower of the two lookups, and the subgraph resolves both in one
  request instead of two in parallel. A trade between latency and throughput, not a clear win.
- **Gateway port on the wire** (constant-latency, 3 s tcpdump on port 5220; `20261101-064921` feddi, `060213`
  Fusion): last request byte to first response byte, median 27.1 ms for feddi (p10 21.4, p90 31.7) and 22.6 ms for
  Fusion (p10 16.9, p90 28.8); same request (1,033 bytes) and response size (87,327 bytes). The gateway's own trace
  measured 25.9 ms, so ~1.2 ms lies between the socket and the trace (reading the request before the filter, writing
  the response) and the rest of k6's extra ~2 ms is outside the gateway. The 4.5 ms gap to Fusion is mostly the
  subgraph calls (accounts and products answer feddi ~2 ms slower, the reviews round is longer).
- **Grouping key** (`20261101-060956`): an array of the requirement values with a cached hash as the key, the
  variables map built once per unique entity, the map sized for all positions. Slower although it does less work
  per position; a fresh baseline (`065724`, same code as `175754`) rules out drift. Not investigated further; one
  suspect is the map sized for every position (most lookups have far fewer unique entities). List presizing was
  not run: the hot lists are already sized, and `ArrayList.grow` in the profile is mostly sampling skid.
- **Fewer Reactor operators** (`perf/exp-fewer-operators`): Reactor takes 17% of the gateway's CPU, 6.4% of it
  subscribing a step's chain and 9% passing signals without a feddi frame. Custom operators replaced 5 operators
  per subgraph call (timeout, timing) and 2–3 per lookup step (map, onErrorResume, map): no measurable gain. The
  remaining Reactor cost is mostly Reactor Netty's own chain per request, which feddi does not assemble. The
  scheduler itself was already free of operators. Reading subgraph responses straight from Netty's buffers was not
  built: the parser and `RawString` would have to read off-heap memory that stays alive until the response is
  written, for at most ~2.5% CPU, and the cheaper exact-size copies were already neutral.
- **Larger young generation** (`233401`, 3g / 2g): noise (−1.4% / +1.0% / −1.0%); the defaults stay.
- **Profile of the combined branch** (`20261101-025329`, constant, 4,689 req/s): no single hot spot is left.
  Subgraph response parsing (`JsonTreeReader`) 14%, response writing (`ResponseWriter` + `JsonBuffer`) 14%, Reactor
  and Netty plumbing without a feddi frame ~30%, the GC 0%. Candidates: grouping entities by a `CompactMap` of their
  variables (hash and equals in `HashMap.computeIfAbsent`, ~5% with the call), the copy of each subgraph response
  into a `byte[]` (23.5% of allocation, ~2.5% CPU in `CompositeByteBuf.getBytes` and `isAccessible`; parsing from
  Netty's buffers would need `RawString` to stop pointing into the array), `ArrayList.grow` (2.2%).
- **Alias with exact copies, on `main`** (`perf/alias-exact-copies`; benchmark config `batching: alias` from the
  fork branch `feddi-alias-batching`, `fec6072`): the padding is removed from `AliasBatch`, one copy per entity.
  2 runs (`20261102-051718`): 4,858 / 1,793 / 4,343. Final 3 runs (`061903`): **4,839 / 1,780 / 4,348**, against
  the `variables` baseline `065724` (4,757 / 1,764 / 4,404) +1.7% / +0.9% / −1.3%; 1.03 / 0.88 / 0.99 of Fusion.
  Kept: a small gain and less code.
- **Merged lookups on top** (`perf/alias-merged-lookups`, 2 runs `054758`): 4,562 / 1,885 / 4,219 (burst CV 3.8%),
  −6.1% / +5.1% / −2.9% against exact copies alone. The same trade as before (`225500`): dropped.
- **Final comparison** (feddi `506b2e0`, 3 runs each, Fusion latest = HotChocolate 16.7.3; the subgraphs stay on 16.7.0): `variables` with Fusion
  (`20261102-070727`) 4,720 / 1,716 / 4,334 against Fusion 4,689 / 2,045 / 4,370, so 1.01 / 0.84 / 0.99; `alias`
  (`082550`) **4,822 / 1,811 / 4,334**, so 1.03 / 0.89 / 0.99 of Fusion and +2.2% / +5.5% / 0.0% against
  `variables`. With alias batching feddi is ahead in constant, level in burst and 11% behind in constant-latency.

### Experiments of 2026-11-18

November measurements that no later document repeats. For newer work, see the
[Fusion 16.8.2 comparison](14-fusion-16-8.md) and, for the subgraph client on plain Netty and connection limits,
[PR #146](https://github.com/feddi-dev/feddi-gateway/pull/146). It measured clear gains for direct Netty where the November
prototype (`perf/netty-client`) had shown only noise.

Benchmark `cfc8a84`, `batching: alias`, 4 gateway hardware threads and one k6 core that was 91–98% busy. Values are
req/s for constant / constant-latency / burst. Single runs are directional.

**Baseline** (`20261118-013940`, feddi release `2026-11-03-0517`, 3 runs): feddi 4,796 / 1,787 / 4,362, Fusion 16.7.6
5,239 / 2,134 / 4,534, so 0.92 / 0.84 / 0.96 of Fusion.

**Kept** ([PR #123](https://github.com/feddi-dev/feddi-gateway/pull/123)), each against the row above it:

| Change | Runs | Result | Difference |
|:--|:--|--:|--:|
| `main` `1a75067` | `20261118-081803` (3) | 4,759 / 1,822 / 4,351 | |
| 8 event loops, two per core | `20261119-062434` (3) | 4,833 / 2,125 / 4,387 | +1.6% / **+16.6%** / +0.8% |
| Merged alias lookups | `20261119-085642`, `095816` (3) | 4,980 / 2,137 / 4,443 | **+3.0%** / +0.6% / +1.3% |

The final comparison (`20261119-102929`, `e56a974`, 3 runs) gave feddi 4,969 / 2,132 / 4,476 and Fusion 16.7.6
5,215 / 2,172 / 4,537: 0.95 / 0.98 / 0.99 of Fusion. Merged lookups had cost constant throughput with 4 loops
(`225500`, `054758` above). With 8 loops they no longer do.

**Dropped.** Don't repeat these without new evidence:

| Experiment | Branch | Runs | Difference | Why |
|:--|:--|:--|--:|:--|
| Stop reading a response once its JSON root ends | `perf/exp-json-end` | `20261118-085856` (3) | −11% / −8% / −7% | The final empty chunk usually arrives with the end of the JSON. Scanning and copying every chunk costs CPU |
| Oracle GraalVM 25 JIT | option | `20261119-070418` (1) | +0.2% / −1.0% / +0.1% | No better than C2 |
| 12 event loops, against 8 | option | `20261119-081631` (1) | −0.7% / +1.4% / −0.8% | Noise |
| 16 event loops, against 8 | option | `20261119-083640` (1) | −1.5% / −2.3% / −0.4% | No gain beyond two per core |
| Shared work-stealing pool for the work after subgraph responses, 4 threads | `perf/shared-pool` | `20261121-084705` (1) | −9.2% / +1.3% / −7.4% | The wait moves from the loops to the pool and each hop costs CPU |
| Same pool, 8 threads | `perf/shared-pool` | `20261121-092736` (1) | −6.5% / −9.6% / −2.5% | Same |
| Same pool, client requests too, 4 threads | `perf/shared-pool` | `20261121-090727` (1) | −12.4% / −8.9% / −9.8% | Same |
| Event loops that steal work from each other | `perf/exp-stealing-loops` | `20261122-045531` (1) | −2.2% / −0.9% / −1.5% | A waiting response waits for a CPU, not for a loop. The `defer` variant was noise, `wake` was slower |
| Event loops that yield after 250 µs | `perf/exp-yield-loops` | `20261122-190950` (1) | −1.8% / −7.5% / −0.5% | More, shorter waits with the same total |
| New client requests as loop tasks, after pending responses | `perf/exp-defer-requests` | `20261122-025013`, `031042` (3) | +0.2% / −0.5% / −0.5% | Responses arrive while the loop is busy, so reordering does not help |
| Fusion's response headers | `perf/exp-fusion-headers` | `20261122-015243`, `022435` (2) | −0.4% / −1.0% (constant, per run) | No effect on k6 |
| At most 2 connections per loop on every subgraph | `perf/exp-max-connections` | `20261122-002324` (1) | +2.4% / **−26.5%** / −0.2% | Calls queue for a connection when subgraphs are slow. 3 and 6 per loop were within noise |

**feddi's queries cost the subgraph the same as Fusion's.** Replaying both gateways' captured Reviews request against
the Reviews subgraph alone (3 × 30 s each, alternating) gave 6,431–6,449 and 6,438–6,447 req/s, with about 0.8 ms of
subgraph CPU per call for both. Fragments, operation names and `Accept` headers are ruled out as the reason for the gap.

## Order

1. Timeout without `Schedulers.parallel` (topic 1): small change, removes cross-thread hops on every call.
2. Response written into a pooled Netty buffer (topic 2): 19% of allocation.
3. Pooled subgraph body arrays and `JsonTreeReader` hot spots (topic 3).
4. Entity keys from raw values, shared walks, fewer copies (topic 4).
5. Heap defaults (topic 5), measured after 2 and 3.
6. Fewer Reactor operators in `StepScheduler` (topic 1), if the gap remains.
