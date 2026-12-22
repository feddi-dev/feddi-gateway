# Five-product latency investigation

## Why we repeated the comparison

[The first AWS session](16-response-storage.md#five-distinct-products) measured higher p95 latency
for the single-pass reader in three pairs at 50 virtual users. The median of the per-run p95s
rose from 9.73 to 10.39 ms. The median of per-run request medians fell from 2.76 to 2.67 ms.
The k6 waiting-time p95 rose from 9.60 to 10.26 ms. Time to receive the body was almost unchanged.
Waiting includes subgraph calls, request scheduling and client observation of the first byte.
It cannot identify how much time the reader spent on the CPU.

## Fresh host, original workload

We used one new staging c6a.4xlarge, the same pinned benchmark `98a624a`, .NET subgraphs and
120-second measurements after warmup. The k6 query required five distinct products with inventory
and reviews. Runs are listed in execution order. IDs omit the UTC date prefix `20261221-` and
are assigned at queue time. Compare builds within a session because absolute latency varied by host
and run.

The candidate `ef90659` compiles requirement bindings and groups lookup operations in the cached
schedule. That takes the separate binding-cache lookup out of the request's merge lock. It also
changes how groups are built, so the experiment cannot isolate one of those costs.

| Build | Run | Requests/s | Median ms | p95 ms | p99.9 ms | CPU ms/request |
|---|---|---:|---:|---:|---:|---:|
| Main `d47072a` | 171252 | 13,202 | 2.37 | 11.81 | 27.27 | 0.275 |
| Reader `de1282c` | 172259 | 13,823 | 2.73 | 9.29 | 23.96 | 0.258 |
| Schedule `ef90659` | 172512 | 13,743 | 2.63 | 9.89 | 25.63 | 0.259 |
| Main | 173843 | 13,546 | 2.46 | 11.03 | 27.11 | 0.265 |
| Schedule | 174710 | 13,670 | 2.67 | 9.87 | 24.92 | 0.260 |
| Reader | 175516 | 13,701 | 2.71 | 9.61 | 25.03 | 0.261 |

Both reader samples had lower p95 than either main sample, reversing the earlier result.
Both schedule samples had higher p95 than either reader sample. The load generator averaged
95–97% of its assigned CPU capacity. At fixed concurrency, faster responses allow more requests
to be sent. Queueing and timing changes are plausible explanations for the variability.
The data do not establish a cause.

## Fixed arrival rates

We changed the k6 scenario to constant-arrival-rate while keeping the product query and checks.
The 10,000/s scenario used 50 preallocated workers with a ceiling of 100. The 5,000/s scenario
used 200 workers. For each rate we measured each build once.

| Target/s | Build | Run | Achieved/s | p95 ms | Dropped iterations |
|---:|---|---|---:|---:|---:|
| 10,000 | Main | 175628 | 9,436 | 10.83 | 67,240 |
| 10,000 | Schedule | 181025 | 9,431 | 10.99 | 67,805 |
| 10,000 | Reader | 181825 | 9,459 | 10.59 | 64,394 |
| 5,000 | Reader | 181914 | 4,992 | 9.89 | 782 |
| 5,000 | Schedule | 183429 | 4,992 | 9.76 | 771 |
| 5,000 | Main | 184256 | 4,992 | 10.29 | 748 |

k6 missed over 5% of scheduled iterations at 10,000/s and about 0.13% at 5,000/s.
Even at 5,000/s the p95 for sending a request was 1.22–1.52 ms, compared with about 0.01 ms
at 50 virtual users. The arrival-rate tests provide context only. They cannot establish a
small improvement at exactly equal load.

## Timing inside the gateway

Separate diagnostic builds recorded the existing controller duration from immediately before
gateway execution through JSON serialization. This includes waiting for subgraphs. It excludes
HTTP request decoding and delivery of the response to k6. Each server percentile covers the
last million completed requests, while k6 covers the whole measured interval. The samples are
unpaired, so subtracting the percentiles would not give network time.

| Build | Probe | Run | Gateway p95 ms | Client p95 ms |
|---|---|---|---:|---:|
| Reader | `65437fa` | 184428 | 4.18 | 10.06 |
| Main | `73cad6c` | 185837 | 4.10 | 10.49 |
| Schedule | `c5852fc` | 190700 | 3.90 | 10.35 |
| Schedule repeat | `c5852fc` | 192416 | 7.40 | 13.98 |
| Reader repeat | `65437fa` | 193939 | 4.45 | 11.04 |

The apparent improvement inside the gateway reversed on repeat. The slowest schedule run
also had the lowest client median (1.93 ms). Large variation with the same binary limits what
we can attribute to a code change. These probes measure the entire execution interval, including
subgraph waits, and cannot isolate contention on the merge lock.

## Decision

Keep the single-pass reader on the review branch. The original p95 increase remains a risk,
but it did not reproduce on the fresh host. The independent schedule experiment had no
repeatable advantage over the reader on the smaller query. On the heavy query the schedule
(191142) measured 5,544 requests/s and 21.64 ms p95 against 5,527 and 21.96 ms for the reader
(192345). A single pair separated by 0.3% in throughput is insufficient to justify the change.

The production branch adds a concurrency test using the same cached plan with different
variables in all three batching modes. The schedule variant and timing probes remain isolated.
The engine suite and Checkstyle passed on the schedule variant. The batching suite including
the new concurrent executions passed on both implementations.

All 19 AWS measurements passed the response checks with zero HTTP failures. Scheduled iterations
that k6 skipped are reported separately above. Local artifacts under
`feddi-repo/load-testing/feddi-gateway-benchmark-infra/results/20261221-171252/session`
include the CSV, verification script and k6 workload modifications. The EC2 instance was
terminated and the root volume was verified absent.

## Third host, December 21, 2026

Two more pairs on a separate c6a.4xlarge used the same five-product query at 50 users.
The reader at `94a615c` includes the same production change as `de1282c`. The vector
experiments were disabled and absent from both revisions. The rows are in execution order.

| Run UTC | Revision | Requests/s | p50 ms | p95 ms | CPU ms/request |
|---|---|---:|---:|---:|---:|
| 232504 | Main `d47072a` | 13,378 | 2.60 | 10.68 | 0.268 |
| 233913 | Reader | 13,340 | 2.43 | 11.38 | 0.269 |
| 234655 | Reader | 13,576 | 2.64 | 10.20 | 0.262 |
| 235432 | Main `d47072a` | 13,441 | 2.55 | 10.76 | 0.268 |

Reader p95 rose 6.5% in the first pair and fell 5.2% in the second. Median per-run p95
was 10.79 ms for the reader and 10.72 ms for main. Two pairs cannot establish equivalence
or a run-order effect. An increase close to the initial 6.8% occurred again in one pair.
The three hosts show no consistent direction. Monitor small-query p95 during rollout.

All four measurements passed response checks with zero HTTP failures. Artifacts are in the
local benchmark results under `20261221-201210/session/verified.csv`. Subsequent test-only
commit `17638ac` added five cases for selection shape and type conditions. In isolation,
`RequirementReaderTest` covered all ten branches in `directField` according to JaCoCo.
