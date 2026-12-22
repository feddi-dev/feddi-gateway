# Single-pass entity lookups and response storage

The production change is in [the consolidated reader](https://github.com/feddi-dev/feddi-gateway/commit/de1282c).
On the heavy query it increased AWS throughput by 2.0%, reduced estimated CPU per request by 4.7%
and lowered p95 by 7.0%. On the [five-product query](#five-distinct-products), p95 increased 6.8%
at 50 concurrent users in the first session. [Two later hosts](17-product-latency.md) showed mixed results. The map storage
experiments reduced allocations in isolation but did not justify a change to the map implementation.
[Skip to the AWS comparison](#cross-mode-check).

## Replay scope

Use this diagnostic to screen changes to cached query execution before running the AWS comparison.
The benchmark uses the engine's existing executable subgraphs. Each JMH trial plans the query,
records successful replies with alias batching, and checks the serialized result against the
monolith and a second execution from replay. An unknown request or execution error fails the trial.

Each measured operation encodes real outgoing requests and matches their bytes within the target
subgraph. It parses fresh mutable objects from the recorded bytes, executes the plan, merges
entities and writes the JSON response. The timed path also includes the replay lookup and a
blocking subscription. It excludes planning, HTTP, network buffers and subgraph computation.
The fixture uses shorter review text than the live benchmark. The results cannot predict AWS RPS
or a gap to Fusion.

## Reproduce

The optional harness is on [perf/execution-jmh](https://github.com/feddi-dev/feddi-gateway/tree/f268c27/gateway/engine/src/jmh).
To compare other revisions, apply the commits from `d47072a..f268c27` to each in a scratch branch.
From `gateway` with JDK 25, use a distinct output file for each revision.

```sh
./gradlew :engine:jmh --args='GatewayReplay -foe true -prof gc -prof dev.feddi.federation.engine.benchmark.ProcessCpuProfiler -rf json -rff /tmp/gateway-replay.json'
```

Defaults are one worker, two fresh JVMs per workload, five one-second warmups and five one-second
measurements per JVM. Use `-p workload=HEAVY` inside the argument string to focus on one query.
JMH reports elapsed time, `cpu` counts process CPU including compiler and GC threads, and
`gc.alloc.rate.norm` reports allocated bytes per execution. Process CPU excludes descheduled time
but still varies with host contention and compilation.

## December 21, 2026 · Response storage

The parser, executor and writer all use CompactMap. We kept one implementation per revision
and varied storage behind its existing API. The control uses separate key and value arrays
with eight slots by default. The first candidate interleaves keys and values in a single array
with four pairs by default. The second keeps three pairs in the map itself and uses an array
for overflow. This tests storage and initial capacity together. It does not isolate the effect
of each choice or test a schema-compiled response layout.

### Diagnostic allocations

Local JDK 25.0.4.1, JMH 1.37, with `-f 1 -wi 6 -i 5` added to the command above.
The host was busy, so local timing was excluded from the decision. Values are bytes per operation,
rounded to the nearest byte. The replay uses alias batching for all three workloads.

| Revision | Heavy query | Five products with inventory and reviews | Users only |
|---|---:|---:|---:|
| Reference `66e4ce1` | 238,090 | 32,096 | 8,104 |
| Single array `39a2859` | 215,538 | 31,008 | 7,624 |
| Three inline pairs `bd6e8ef` | 207,563 | 29,928 | 7,344 |

### AWS constant load

One c6a.4xlarge, benchmark `98a624a`, .NET subgraphs, default launcher settings and
120 seconds per measurement after warmup. Each run used the same host, sequentially.
The harness verified the gateway checkout and the Fusion 16.8.2 .NET 11 Native AOT build.
Run IDs below omit the UTC prefix `20261221-`. Approximate CPU milliseconds per request
use four assigned logical CPUs times average utilization divided by throughput, converted to ms.
Under constant load on the heavy query the load generator used 94–98% of its core, which can limit throughput.

| Build | Run | Requests/s | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|
| Main `d47072a` | 074039 | 5,403 | 23.51 | 0.671 | 1,309 |
| Fusion 16.8.2 AOT | 074039 | 5,592 | 18.84 | 0.564 | 62 |
| Single array | 074223 | 5,280 | 24.37 | 0.694 | 1,298 |
| Three inline pairs | 080512 | 5,238 | 24.64 | 0.709 | 1,288 |
| Main again | 081312 | 5,368 | 23.54 | 0.678 | 1,300 |
| Packed index `34f88ed` | 082156 | 5,355 | 23.58 | 0.679 | 1,322 |

The single array and inline pairs cut heavy-query allocation by 9.5% and 12.8% respectively in replay.
Both had lower throughput, higher p95 and higher CPU per request than both AWS controls. The packed
index stored the first position per hash bucket in one long for maps up to 15 fields. It was close to
the second control with no positive signal. None justified a repeat. One sample per candidate can
screen for promising directions but cannot establish small effects.

A separate probe counted the same target map visited more than once within one lookup. There were
zero duplicates in 1,005 visits over the three batching modes of the executable heavy-query fixture.
Equal entity keys often belong to different mutable response positions. Skipping merges for equal
keys would leave some positions incomplete. Removed the probe without running it on AWS.

### Further execution experiments

Each candidate below starts from `d47072a`. Run IDs are assigned when the script queues a run,
so they can precede the end of an earlier run. The remote harness serializes execution.

| Build | Run | Requests/s | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|
| Compiled keys `7054c07` | 082416 | 5,354 | 23.71 | 0.680 | 1,357 |
| Share leaves `d312133` | 083010 | 5,396 | 23.24 | 0.672 | 1,330 |
| Direct response `d4961da` | 084416 | 5,284 | 24.23 | 0.695 | 1,311 |
| Direct requirements `ca215bd` | 084549 | 5,474 | 21.79 | 0.643 | 1,312 |
| Integer encodings `0b6b828` | 085849 | 5,359 | 23.46 | 0.677 | 1,311 |
| Deferred string cache `161ade7` | 090626 | 5,381 | 23.37 | 0.672 | 1,299 |
| Main `d47072a` | 090749 | 5,382 | 23.34 | 0.671 | 1,322 |
| Direct requirements again | 092157 | 5,486 | 22.00 | 0.646 | 1,288 |
| Consolidated reader `de1282c` | 092933 | 5,474 | 22.01 | 0.645 | 1,306 |
| Consolidated reader again | 093818 | 5,518 | 21.75 | 0.639 | 1,306 |
| Consolidated reader after add-ons | 111507 | 5,416 | 22.33 | 0.653 | 1,302 |
| Late reader control | 123920 | 5,494 | 21.56 | 0.641 | 1,321 |
| Late main control | 125601 | 5,339 | 23.82 | 0.683 | 1,302 |

- The compiled layout checks the actual JSON keys against the subgraph operation and shares a
  read-only key array until a merge or unexpected field requires private keys. Neither this scheme
  nor the packed index eliminated all name searches. A fully indexed executor would be a larger change.
- Sharing a leaf map's arrays until first mutation was inside the control range. The direct writer
  reserved a Netty buffer with a heap fallback for growth and errors. The cost of individual writes
  and changed buffer implementation could outweigh the saved copy. The experiment only measures the
  combined effect. Neither caching small integer encodings nor delaying the string cache improved throughput.
- Lookup preparation used to build a filtered list of positions and then read requirements again.
  The prototype cached simple source fields for steps with no operation variables. It beat every main
  sample twice. The consolidated reader binds each variable independently, including mixed selections,
  and returns the variables or skips a position in a single pass. An absent source excludes a position.
  An explicit null still participates in null propagation. Query variables are copied before an entity
  overrides them. Conditional paths, nested data and alternatives keep their existing selection rules.
  Only the bindings are cached, never request data.

### Cross-mode check

All measurements used the same host. For constant
load use the medians of four measurements each for main and the consolidated reader, including the late controls. Fusion has one measurement
per mode. Fixed latency and burst have one measurement per build (093121 and 093818), so small
differences are inconclusive.

| Mode | Main requests/s | Reader requests/s | Fusion requests/s | p95 ms, main / reader / Fusion | CPU ms/request, main / reader / Fusion |
|---|---:|---:|---:|---|---|
| Constant | 5,375 | 5,484 | 5,592 | 23.53 / 21.88 / 18.84 | 0.675 / 0.643 / 0.564 |
| Fixed latency | 2,327 | 2,331 | 2,326 | 26.86 / 26.77 / 26.94 | 0.138 / 0.125 / 0.098 |
| Burst | 4,566 | 4,582 | 4,645 | 132.92 / 127.55 / 125.85 | 0.700 / 0.665 / 0.581 |

Retain the consolidated reader for review. All four constant runs exceed the highest control and use less CPU per
request. Median throughput increased by 2.0%, estimated CPU per request fell by 4.7% and p95 fell
by 7.0%. The gap to Fusion on constant throughput was 1.9%. CPU per request remains about 14%
higher. The gain applies to the work of resolving entity requirements and will vary with query shape.

The full test script on `de1282c` passed 2,368 tests with one skipped, including 362 integration tests
and 35 end-to-end tests. Engine Checkstyle passed. The production branch contains one requirement
reader with no benchmark-specific conditions.

### Experiments on top of the consolidated reader

Each add-on below starts from `de1282c`. Use the reader alone as the control.

| Change | Run | Requests/s | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|
| Reuse cached alias and variable names `2412e70` | 102129 | 5,419 | 22.01 | 0.648 | 1,314 |
| Compact batch results and lazy error lists `99889e9` | 102904 | 5,478 | 21.91 | 0.641 | 1,309 |
| Shared leaves `b6d002b` | 103640 | 5,437 | 21.74 | 0.642 | 1,310 |
| Reuse scheduler edges and avoid streams `251c6db` | 105429 | 5,483 | 21.69 | 0.640 | 1,298 |
| Reuse duplicate variable maps `e923202` | 110731 | 5,469 | 21.88 | 0.644 | 1,302 |

All five add-ons were inside the reader's observed throughput range (5,416–5,518).
None showed enough additional benefit across throughput, CPU and latency to keep.

### Five distinct products

[Follow-up on a fresh AWS host](17-product-latency.md) found lower reader p95 than main in both
repeats. A third host split the two pairs. The cause of the earlier increase remains unresolved.

A separate k6 workload asks for the five products and their inventory and reviews. The check
requires five different UPCs and checks the response structure without review authors.
The order was main, reader, reader, main, main, reader. Paired repeats were added because the
reader showed higher tail latency despite similar throughput.

| 50 virtual users | Runs | Requests/s | p95 ms | CPU ms/request |
|---|---|---|---|---|
| Main | 103756, 113042, 113836 | 13,350 / 13,476 / 13,364 | 9.45 / 9.73 / 10.73 | 0.266 / 0.265 / 0.266 |
| Reader | 105204, 111530, 115244 | 13,466 / 13,388 / 12,996 | 9.76 / 10.39 / 12.63 | 0.264 / 0.266 / 0.278 |

Median throughput was 13,364 vs 13,388 requests/s (+0.2%) and median CPU per request was the
same to three decimals. Reader p95 was higher in all three pairs. Median p95 increased from 9.73
to 10.39 ms (+6.8%). This is a regression risk for small queries at high concurrency. Both builds
had worse tail latency in the last pair. The third reader sample remains included.

At 10 virtual users, the reader (121630) measured 10,813 requests/s, p95 1.56 ms and 0.293 CPU
ms/request. Main (123035) measured 10,823 requests/s, p95 1.52 ms and 0.304 CPU ms/request.
One pair cannot establish a difference at this concurrency.

### Profiling and follow-up changes

Run 113329 used JFR on the consolidated reader (5,383 requests/s) and is excluded from unprofiled
comparisons. Of 39,091 execution samples in the larger recording, the top frames included
`JsonTreeReader.readObject` (6.44%), `CompactMap.indexOf` (5.69%), `JsonTreeReader.skipString` (5.40%),
`JsonBuffer.write` (4.60%) and `ResponseWriter.writeValue` (4.34%). About 29% of the index lookup
samples came from target traversal and 21% from field merges. Allocation sample weights were
24% byte arrays, 17% object arrays, 11% string arrays, 9% compact maps and 8% raw strings.

| Change from `de1282c` | Run | Requests/s | p95 ms | CPU ms/request | Peak RSS MiB |
|---|---|---:|---:|---:|---:|
| Cache traversal paths and validate position hints `18d4d4b` | 115510 | 5,508 | 21.38 | 0.636 | 1,316 |
| Iterate lookup fields once per position group `14d2b9a` | 120815 | 5,488 | 21.95 | 0.644 | 1,289 |
| Fast check for adjacent JSON tokens `b2f12da` | 121552 | 5,509 | 21.37 | 0.636 | 1,311 |
| Repeat traversal | 123811 | 5,497 | 21.95 | 0.641 | 1,307 |
| Repeat adjacent tokens | 125331 | 5,475 | 21.72 | 0.645 | 1,309 |

The traversal repeat was within 3 requests/s of the late reader control, with the same estimated
CPU per request. The whitespace repeat fell below the control. Drop both and the neutral merge change.

### Verification and artifacts

The 38 runs covered 18 candidate revisions and produced 44 k6 summaries. All passed their checks
and had zero HTTP failures. The benchmark revision was `98a624a1965ea2da0066766b327b58dd6998a534`.
The staging harness used PR 432's instance reuse option and pinned Fusion to Native AOT.
The local benchmark archive under `feddi-repo/load-testing/feddi-gateway-benchmark-infra/results`
contains each run and a CSV in `20261221-074039/session`. The benchmark instance was terminated
and the root volume was verified absent.
