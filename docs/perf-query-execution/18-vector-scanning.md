# Scanning JSON strings on JDK 25

## What changed

The gateway skips over subgraph string values to keep their original UTF-8 bytes for output.
The existing scanner checks eight bytes per iteration. With the optional JDK Vector API,
the scanner reads the platform's preferred vector width and finds the first quote, backslash
or ASCII control byte. Both scanners hand off to the same code for escapes, validation and
the last partial block. The change applies to every string value read by `JsonTreeReader`.
The benefit depends on string lengths, escape frequency, the JDK and the processor.

The experimental implementation is on [perf/optional-vector](https://github.com/feddi-dev/feddi-gateway/tree/9049a27).
On this branch the normal launch command keeps the existing scanner. To try the optional path on a JDK 25
runtime that includes `jdk.incubator.vector`, append `--add-modules=jdk.incubator.vector`
to `JAVA_OPTS` for the distribution launcher. For Docker, add the option to `JAVA_TOOL_OPTIONS`.
The JVM warns about the incubating module. A runtime that lacks the module fails to start if
the option is explicitly supplied. Compilation requires the module in the JDK 25 toolchain.

Run the engine tests from `gateway` with `./gradlew :engine:test` and
`./gradlew :engine:test -PvectorScan`. A Jackson comparison covers quote, escape and UTF-8
sequences at offsets 0 through 80. The same test checks rejection of raw tabs.

## Measurement

PR #143 at `94a615c` was the control. Each row used a fresh gateway process, the same staging
c6a.4xlarge, four gateway hardware threads, .NET subgraphs and 120 seconds of constant load.
Benchmark commit `98a624a`, PR #432 harness, December 21, 2026. IDs are UTC queue times.
The harness serializes runs, so the IDs can precede actual starts by several minutes.
CPU ms/request is estimated from average gateway utilization multiplied by four threads
and divided by throughput. Each latency column reports a client percentile.

The main comparison uses only unmodified controls and the final opt-in implementation.
The mandatory-module prototype is a separate measurement. A single measurement screens
each other idea. A separate head-to-head run used only Fusion 16.8.2 .NET 11 Native AOT.

## Heavy query

Medians of the first three controls and three optional-vector trials, before the
dedicated Fusion comparison. Each percentile is the median of three per-run percentiles.

| Metric | PR #143 | Optional vector enabled | Change |
|---|---:|---:|---:|
| Requests/s | 5,488.73 | 5,534.87 | +0.84% |
| CPU ms/request | 0.6456 | 0.6192 | −4.09% |
| p50 ms | 7.012 | 7.258 | +3.51% |
| p95 ms | 22.022 | 20.467 | −7.06% |
| p99.9 ms | 43.380 | 40.471 | −6.71% |

All three vector trials had lower estimated CPU per request, p95 and p99.9, and higher
p50 than any of the three controls. k6 used 97–98.5% of its assigned capacity. A busy
load generator can limit throughput and affect observed latency. These measurements
do not isolate server latency or predict how much capacity a separate load host would reveal.

## Five products

Two pairs at 50 concurrent users in opposite order. The candidate was faster at p95
(9.51 vs 10.71 ms and 10.65 vs 11.67 ms) and slower at p50 (2.79 vs 2.56 ms and
2.53 vs 2.38 ms). The workload has shown substantial run-to-run variability on previous
hosts. Treat these observations as a reason to monitor both percentiles.

## Candidate notes

- `ff034b5` finds the first special byte with a word mask. The throughput was close to both early controls.
- `MaxInlineLevel=22` changes the JVM inlining limit. It showed no throughput gain.
- `ce0a945` requires the incubating module. The optional version `9049a27` keeps the ordinary runtime usable.
- `9e6ea14` reserves space for a JSON field name and raw string together. The smaller number of capacity checks gave no measurable advantage.
- `f2942eb` validates field names on input and indexes a shared layout for small response objects, including a cached sequence of merged fields. CPU and p95 increased. This prototype still uses the map API and falls back to private keys for divergent rows. A fully compiled executor with direct slots across steps remains untested.
- `cd25e74` uses a short prefix to find a cached name and compares the full token before accepting a hit. It can evict entries for names sharing a prefix. It showed no gain.
- `56e98db` checks key references before hashing. The standalone result was close to the controls.
- Adding reference-first lookup to the optional scanner (`a509ae6`) produced 5,541 requests/s. Adjusting the Parallel GC survivor ratio to 16 produced 5,534. Both were within the scanner's observed range.
- Without the module the optional build measured 5,455 and 5,445 requests/s. An attempt to restore the original word loop inline (`3a3a989`) measured 5,418. These trials do not establish why throughput fell.

## Correctness

On `9049a27`, local JDK 25 runs with the vector module enabled covered 1,854 engine tests
(one skipped), 122 application tests and 362 integration tests. Docker Desktop was stopped
at the first end-to-end attempt. After starting Docker, the 35 end-to-end tests passed
uncached both with default settings and with the module explicitly enabled in the test
gateway container. The parser suite also passed without the module. Engine Checkstyle passed.

## Final comparison and decision

The dedicated constant-load run `230855` verified Fusion 16.8.2 .NET 11 Native AOT.
The optional scanner delivered 5,463 requests/s versus Fusion at 5,614 (−2.7%).
Client p95 was 20.54 vs 18.68 ms. Estimated CPU per request was 0.624 vs 0.565 ms.
One comparison cannot establish a stable gap. The next PR #143 control delivered 5,459
requests/s, only four below the vector result. Its p95 was 21.75 ms and CPU was 0.645 ms.

Including these late results, four controls versus four enabled runs give median throughput
of 5,488 vs 5,529 (+0.74%), CPU of 0.645 vs 0.622 ms (−3.64%), p95 of 21.89 vs 20.50 ms
(−6.33%) and p50 of 7.05 vs 7.30 ms (+3.49%). The control drift weakens the throughput
claim. Every enabled run had lower CPU and p95 and higher p50 than every control.
The default path was around 0.7% below the first three controls, close to the late control.

Keep the scanner as an opt-in experiment, separate from PR #143. The lower CPU and tail
latency warrant further work, but the median latency cost and incubator dependency argue
against changing the default. A useful next measurement is a load generator with spare
capacity at matched request rates. We used the standard shared host for this session.
The workload did not cover fixed latency or burst. General lazy materialization of objects
also remains open. The gateway already defers decoding string values.

## Run log

The CSV, verifier and remote workloads are under the local benchmark results directory in
`20261221-201210/session`. The later five-product comparison against main is separate from
the vector trials. Test-only commit `17638ac` leaves the measured reader code unchanged.

| Run UTC | Build | Revision | Query | Requests/s | p50 ms | p95 ms | CPU ms/request |
|---|---|---|---|---:|---:|---:|---:|
| 201210 | PR #143 | 94a615c | Heavy | 5,489 | 6.92 | 22.33 | 0.6509 |
| 202333 | Word mask | ff034b5 | Heavy | 5,486 | 7.08 | 21.75 | 0.6436 |
| 203226 | Inlining 22 | 94a615c | Heavy | 5,470 | 7.08 | 21.97 | 0.6463 |
| 203342 | Required vector | ce0a945 | Heavy | 5,547 | 7.26 | 20.49 | 0.6222 |
| 204909 | Bulk writer | 9e6ea14 | Heavy | 5,467 | 7.01 | 22.26 | 0.6484 |
| 205742 | PR #143 | 94a615c | Heavy | 5,493 | 7.01 | 22.02 | 0.6456 |
| 205837 | Optional vector on | 9049a27 | Heavy | 5,522 | 7.26 | 20.65 | 0.6259 |
| 211314 | Indexed fields | f2942eb | Heavy | 5,397 | 6.79 | 23.33 | 0.6723 |
| 212103 | Prefix cache | cd25e74 | Heavy | 5,471 | 6.89 | 22.54 | 0.6518 |
| 212849 | Reference scan | 56e98db | Heavy | 5,498 | 7.04 | 21.86 | 0.6404 |
| 213635 | Optional vector on | 9049a27 | Heavy | 5,578 | 7.19 | 20.47 | 0.6182 |
| 214418 | PR #143 | 94a615c | Heavy | 5,488 | 7.09 | 21.73 | 0.6400 |
| 214544 | Optional vector off | 9049a27 | Heavy | 5,455 | 7.04 | 22.20 | 0.6502 |
| 220028 | Optional vector on | 9049a27 | Five products | 13,553 | 2.79 | 9.51 | 0.2627 |
| 220807 | PR #143 | 94a615c | Five products | 13,484 | 2.56 | 10.71 | 0.2646 |
| 221544 | Vector + references | a509ae6 | Heavy | 5,541 | 7.27 | 20.48 | 0.6197 |
| 222324 | Vector + survivor ratio 16 | 9049a27 | Heavy | 5,534 | 7.31 | 20.39 | 0.6218 |
| 223103 | Optional vector on | 9049a27 | Heavy | 5,535 | 7.33 | 20.25 | 0.6192 |
| 223840 | Optional vector off | 9049a27 | Heavy | 5,445 | 7.05 | 22.30 | 0.6506 |
| 224106 | PR #143 | 94a615c | Five products | 13,335 | 2.38 | 11.67 | 0.2687 |
| 225408 | Optional vector on | 9049a27 | Five products | 13,621 | 2.53 | 10.65 | 0.2645 |
| 225759 | Inline fallback | 3a3a989 | Heavy | 5,418 | 7.24 | 21.78 | 0.6461 |
| 230855 | Optional vector on | 9049a27 | Heavy | 5,463 | 7.42 | 20.54 | 0.6241 |
| 230855 | Fusion AOT | Fusion | Heavy | 5,614 | 7.49 | 18.68 | 0.5645 |
| 231222 | PR #143 | 94a615c | Heavy | 5,459 | 7.17 | 21.75 | 0.6447 |
| 232504 | Prior main | d47072a | Five products | 13,378 | 2.60 | 10.68 | 0.2676 |
| 233913 | PR #143 | 94a615c | Five products | 13,340 | 2.43 | 11.38 | 0.2691 |
| 234655 | PR #143 | 94a615c | Five products | 13,576 | 2.64 | 10.20 | 0.2621 |
| 235432 | Prior main | d47072a | Five products | 13,441 | 2.55 | 10.76 | 0.2681 |

All 29 measurements passed the application checks with no HTTP failures or dropped iterations.
The instance was terminated and its root volume was verified absent.

## Four k6 threads, December 21, 2026

[Benchmark harness PR #433](https://github.com/feddi-dev/feddi-repo/pull/433) ran the heavy
constant workload on one staging c6a.8xlarge using benchmark `98a624a` and .NET subgraphs.
Each measurement used a fresh gateway process, 50 virtual users and 120 seconds of load.
Four k6 threads, four gateway threads and eight subgraph threads stayed fixed. The two builds
had identical launcher flags apart from `--add-modules=jdk.incubator.vector` on `9049a27`.
The scanner is the only production code difference. The rows show execution order with
December 22 UTC queue times.

| Run | Revision | Requests/s | p50 ms | p95 ms | p99.9 ms | CPU ms/request | k6 CPU | Gateway CPU |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| 005923 | Main `8b3c0c2` | 6,133 | 4.51 | 22.86 | 41.70 | 0.643 | 59.8% | 98.6% |
| 010902 | Vector `9049a27` | 6,313 | 4.48 | 21.96 | 41.30 | 0.625 | 61.0% | 98.6% |
| 011717 | Vector `9049a27` | 6,425 | 4.62 | 20.98 | 40.55 | 0.610 | 61.9% | 98.0% |
| 012610 | Main `8b3c0c2` | 6,190 | 4.41 | 22.97 | 42.21 | 0.637 | 60.8% | 98.5% |

Throughput rose 2.9% in the first pair and 3.8% in reverse order. Across two runs per build,
mean throughput increased from 6,162 to 6,369 requests/s (+3.36%). Estimated CPU per request
fell 3.50% and the mean of run p95 values fell 6.32%. Mean p50 increased 2.04% (0.09 ms),
with different directions across pairs. k6 had spare capacity. All four runs passed response
and CPU placement checks with no HTTP failures or dropped iterations.

The repeat confirmed the direction of the throughput, CPU and p95 results. We stopped after
two pairs. Recommend review as an opt-in optimization given the incubator dependency.
These runs do not establish a new Fusion gap or measure the disabled path, smaller queries
or burst traffic. The AWS instance and root volume were verified gone.
