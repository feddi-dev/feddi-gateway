# From the Netty prototype to a production subgraph client

Claude handoff • December 23, 2026 • `feddi-dev/feddi-gateway`

## Decision

[Adaptive concurrency experiments](#adaptive-concurrency-study) found that a low fixed cap and several automatic limits lose throughput when a service becomes slower. Keep per-destination settings and bounded admission. Leave automatic enforcement off until it handles baseline latency changes.

Keep the current Reactor Netty client as the default during validation. The direct HTTP/1.1 prototype is worth developing behind an opt-in setting. The median improved at equal scheduled rates through 6,100 requests/s and at 25 concurrent users, but worsened at 50. On a fresh host, a per-subgraph concurrency limit mitigated the 50-user slowdown. See the timing and capacity study below for its p95 cost. A throughput gain alone does not settle the latency tradeoff.

Start a clean branch from current main. Review [the prototype diff](https://github.com/feddi-dev/feddi-gateway/compare/fac1dad...f1adba2) and port the tests in `75a5a05` first. Use `f1adba2` on `perf/netty-subgraph-prototype` as the reference implementation. Keep the two earlier tuning branches separate. The [experiment log](18-transport-handoff.md) records the rationale and AWS setup. Read the gateway and load-testing CLAUDE files before starting.

## Latency investigation

In two 120-second runs per build on one host, throughput rose 9.90% and mean latency fell 9.57%. The median rose from 4.47 to 5.66 ms while p95 fell from 20.81 to 14.80 ms. The five-product median fell in a separate single pair. All figures here are k6 measurements. Summaries across runs average the per-run statistics.

| Heavy, 50 users | Main | Direct | What the measurement covers |
|---|---:|---:|---|
| Median time waiting for first byte | 4.32 ms | 5.50 ms | From finishing the request upload to receiving the first response byte |
| Median time sending | 0.009 ms | 0.009 ms | Request upload |
| Median time receiving | 0.051 ms | 0.048 ms | Transfer after first byte |
| p90 duration | 16.58 ms | 11.90 ms | End-to-end HTTP duration |
| p99.9 duration | 39.75 ms | 33.59 ms | Far tail |
| Estimated average outstanding HTTP requests | 48.16 | 47.86 | Throughput multiplied by mean duration in seconds |
| Subgraph CPU utilization | 90.76% | 92.26% | Eight allocated hardware threads |

The change appears before the response body reaches k6. Separate medians do not add up to a request trace. This rules against slower body transfer as the main explanation. It does not distinguish gateway queuing, execution, serialization before the first byte or downstream work. The 50 concurrent users generated more traffic against direct Netty, so the original test cannot isolate the effect of load.

### Fresh AWS study

One fresh staging c6a.8xlarge, benchmark `98a624a`, main `fac1dad` versus direct `f1adba2`, 4 gateway, 8 subgraph and 4 k6 hardware threads. All phases used the original heavy query and checks. Keep the 120-second warm-up. Read the custom phase metrics in each k6 summary. The harness combines phases and gaps in its headline rate, which is meaningless for this diagnostic. Run IDs below share the UTC prefix `20261223-`.

**First pair, main 172110 then direct 173059.** A fresh 38-second 50-user phase reproduced the slowdown. Median HTTP duration rose from 4.63 to 5.71 ms and median waiting time from 4.55 to 5.61 ms. The mean fell from 7.49 to 6.75 ms, p95 from 21.92 to 15.00 ms and p99 from 30.51 to 22.83 ms. The two constant-arrival phases suggested lower medians with direct Netty, but k6 dropped 2,561 scheduled iterations on main and 2,108 on direct across both rates. Treat those phases as exploratory.

**Second pair, direct 173920 then main 174707.** To check the effect of different throughput, 96 k6 workers shared an exact number of scheduled requests. Each phase lasted 36 seconds. Exclude the first five seconds and final second by scheduled slot. Both builds completed all 543,600 iterations, with no interruptions or dropped iterations. Each measured window contained the same 105,000, 165,000 or 183,000 requests on both builds.

| Scheduled requests/s | HTTP p50 ms, main → direct | HTTP p95 ms | HTTP p99 ms | Scheduled time to completion p50 ms |
|---:|---:|---:|---:|---:|
| 3,500 | 1.28 → 1.20 | 3.74 → 3.45 | 7.91 → 7.55 | 1.71 → 1.57 |
| 5,500 | 3.62 → 2.65 | 15.30 → 13.49 | 27.06 → 24.70 | 4.18 → 3.18 |
| 6,100 | 5.24 → 3.65 | 20.88 → 16.61 | 33.60 → 29.30 | 6.26 → 4.34 |

Pacing is imperfect. Workers can start late and catch up in bursts. At 6,100/s median start delay was 0.36 ms on main and 0.33 ms on direct, with p95 delays of 16.26 and 15.95 ms. At 5,500/s main had a 181 ms maximum delay. Scheduled-to-completion times include that delay and use a millisecond clock. This compares equal request budgets, not identical arrival timestamps. One pair is insufficient to promise a latency improvement for production traffic.

**Third pair, main 175510 then direct 180640.** Per-user k6 metrics after the first five seconds of each phase distinguish a shift across users from an unusually busy subset. These extra metrics add load to k6. Compare within this pair.

| Users | Approx. requests/s, main → direct | p25 ms | p50 ms | p75 ms | p95 ms | p99 ms |
|---:|---:|---:|---:|---:|---:|---:|
| 25 | 5,784 → 6,146 | 2.50 → 2.44 | 3.33 → 3.12 | 4.56 → 4.18 | 8.37 → 7.63 | 14.58 → 13.73 |
| 50 | 6,269 → 6,786 | 3.30 → 3.66 | 4.73 → 5.64 | 9.54 → 8.52 | 21.41 → 16.14 | 29.93 → 25.36 |

At 50 users, individual user medians ranged from 4.57 to 4.98 ms on main and 5.54 to 5.73 ms on direct. The busiest fifth completed 20.4% and 20.3% of all requests respectively. A few users dominating the aggregate cannot explain the regression. At 25 users the individual medians ranged from 3.16 to 3.39 ms on main and 3.05 to 3.15 ms on direct.

**Interpretation.** The slowdown is real under high closed-loop concurrency. The lower half of the latency distribution worsens while the upper quartile and tail improve. Reducing the long waits saves enough total time for the mean to improve, even as the median rises. Netty finishes more work per second under the same concurrency. At equal scheduled request counts through 6,100/s we saw no median penalty. This supports a load-dependent shift in waiting time. It does not prove whether subgraph queues, channel reuse, the timing of request bursts or event-loop scheduling caused it. Do not claim a fix or a universal 50-user threshold.

The six diagnostics passed all HTTP and GraphQL checks. The two arrival-rate runs had the drops listed above. The durable archive under the sibling benchmark results folder contains the session scripts in `20261223-172110/session`. Restore each pair of scripts under the harness's scripts and remote directories using its original name. The custom k6 metrics are required to analyze these runs.

## Reviews concurrency and the heavy-query median

**Finding.** At 50 concurrent users the direct client increased the work reaching already busy subgraphs. Most of the median slowdown we could localize was on the Reviews round trip. Reducing concurrency there moved part of the wait to a gateway connection queue and substantially shortened the time spent waiting downstream. This is a measured mitigation for this workload. It does not identify a single faulty Netty method or prove that every subgraph needs throttling.

### Where time went

Isolated diagnostic branch `perf/trace-transport-wait`, commit `5b6d1cd`. A startup flag selected the Reactor or direct client. Approximately one request in 128 carried an internal sampling marker. Each of four .NET subgraphs returned same-host timestamps at middleware entry and OnStarting. Gateway probes recorded dispatch, header receipt and completed body copy. The intervals include scheduling and buffering. The dispatch timestamp precedes the write, and OnStarting precedes actual transmission. These are not kernel packet timestamps. Exclude the final two seconds and use the preceding 108 seconds of samples. Use the clean, uninstrumented builds for throughput.

| Median Reviews phase, ms | Reactor | Direct | Direct, limit 2 |
|---|---:|---:|---:|
| Before dispatch, including acquisition | 0.016 | 0.008 | 0.183 |
| Dispatch to .NET middleware | 0.196 | 0.332 | 0.094 |
| Middleware to response starting | 0.337 | 0.337 | 0.331 |
| Response starting to gateway headers | 0.772 | 1.096 | 0.397 |
| Whole call through body copy | 1.448 | 2.069 | 1.432 |
| Sampled gateway requests | 5,552 | 5,727 | 6,118 |

The other three whole-call medians all improved with direct Netty. Accounts went from 0.751 to 0.562 ms, Products from 0.740 to 0.555 ms and Inventory from 0.771 to 0.650 ms. Each sample had all four calls. Their intervals overlap and the medians do not add. The probe uses the existing app handlers and additional benchmark-only middleware. Do not ship it. The data cannot separate .NET scheduling and flushing, socket transit and Netty read scheduling within the response interval.

### Same-host interventions

Staging c6a.8xlarge, benchmark `98a624a`, main `fac1dad` and direct `f1adba2`, 50 users, 120 seconds warm-up and 120 measured. Gateway and k6 each used four hardware threads. Unless specified, subgraphs shared eight threads. Only the Reviews subgraph setting changed in the cap trials. All 16 runs passed checks without HTTP failures or dropped iterations. IDs below have UTC prefix `20261223-`. Two-run rows average the run summaries, including their percentiles.

| Heavy query | Requests/s | p50 ms | p95 ms | Runs |
|---|---:|---:|---:|---|
| Main, defaults | 6,558 | 4.488 | 20.72 | 204725, 213509 |
| Direct, defaults | 7,259 | 5.661 | 14.47 | 202408 |
| Direct, limit 5 | 7,264 | 5.596 | 14.79 | 205514 |
| Direct, limit 3 | 7,359 | 5.012 | 15.92 | 211926 |
| Direct, limit 2 | 7,241 | 4.296 | 17.95 | 210344, 212717 |
| Main, limit 2 | 6,558 | 4.134 | 21.29 | 215053 |
| Main, 12 subgraph threads | 6,501 | 3.829 | 23.84 | 203940 |
| Direct, 12 subgraph threads | 7,455 | 3.737 | 18.95 | 203153 |
| Direct, 12 threads with DOTNET_PROCESSOR_COUNT=8 | 7,414 | 3.622 | 19.72 | 211136 |

1. Direct with limit 2 versus default main gained 10.42% throughput and lowered p50 by 4.27% and p95 by 13.35%. Both capped direct measurements beat both default main runs on all three metrics.
2. Relative to default direct, limit 2 gave up 0.25% throughput and lowered p50 by 24.11%, but p95 rose 24.12%. This is a tradeoff. If tail latency matters most, the uncapped direct client won here.
3. Relative to equally capped main, capped direct still had 3.91% higher p50, with 10.41% higher throughput and 15.65% lower p95. Capped main had only one run. Do not claim the gap is gone for equivalent tuning.
4. Increasing only subgraph CPU capacity lowered direct p50 from 5.661 to 3.737 ms and subgraph utilization from 92.86% to 79.43%. The improvement persisted when explicitly setting the .NET processor count to eight. The extra capacity is diagnostic and must remain separate from published eight-thread comparisons.
5. The five-product query on direct measured 17,763 requests/s, 1.36 ms p50 and 9.74 ms p95 with limit 2 (215841), versus 17,296, 1.42 ms and 9.92 ms by default (220630). One pair showed no penalty. Instrumented runs were 200557, 201543 and 214301 in table column order.

### Production recommendation

Retain configurable per-subgraph concurrency. Test capacity first when a downstream is busy. If CPU is constrained, sweep a per-destination connection budget and select against both median and tail latency targets. For this benchmark only, add the following to the Reviews subgraph's config.yaml to reproduce the low-median variant.

```yaml
maxConnections: 2
```

The value is per event loop and per destination, not a fleet-wide limit. A gateway-level maxConnections setting currently overrides a subgraph value in FeddiGatewayReloadService.withClientSettings. Verify the effective value before testing. No production config or defaults were changed. Avoid hardcoding a subgraph name, a global cap or an adaptive policy based on this one workload.

Before rollout, repeat the equally tuned comparison on a fresh host, test a representative production query mix and TLS, and bound pending acquires with cancellation and deadlines. Instrument queue time and occupancy separately from downstream response time. Roll back the cap if queue wait, p95 or timeouts violate the service objective. Keep the original benchmark profile for like-for-like comparisons.

## Adaptive concurrency study

**Keep automatic tuning experimental.** On the direct HTTP prototype, a bounded queue per destination and event loop could protect a busy subgraph. The tested latency algorithms also limited healthy services when their baseline response time changed. Separate the decision to bound queues from the decision to tune concurrency automatically.

### What is configuration and what requires code

- The existing built-in client supports `maxConnections`. This is a connection ceiling per event loop and destination, not a request rate or a fleet-wide concurrency limit. With HTTP/1.1 and one call per channel it limits active calls. A gateway-wide value overrides an individual subgraph value. Check the effective setting. Include all loops, replicas and other callers when budgeting a downstream's capacity.
- Keep defaults for unmeasured services. Lower a limit only where load tests show that more in-flight work stops increasing completions or hurts a latency objective. Measure both ends of the queue. The prior Reviews value of two is workload-specific. At a fixed rate, a higher baseline round-trip time requires more in-flight requests.
- Add production safeguards independently. Limit pending work by time and count. Use remaining request deadlines so callers do not spend their entire budget waiting for a channel. Remove cancelled waiters promptly, give back permits exactly once and map admission failures into the normal subgraph error path. Do not retry mutations automatically. Report admitted, active, queued, rejected and expired counts, queue wait, service time, timeout rate and HTTP 429/503 per destination. Keep request and response hooks intact.
- A later automatic controller should initially run in observation mode. Compare its proposed changes with observed throughput, error signals and queue time. Use an explicit hard ceiling. Check for slowdowns due to network latency, mixed operations and genuine overload before enabling enforcement.

### Same-host AWS measurements

Four gateway, four k6 and eight subgraph hardware threads on one staging c6a.8xlarge, benchmark `98a624a`, 50 users, 120 seconds warm-up and 120 measured. All 14 runs passed checks with no HTTP failures or dropped iterations. The control is the unmodified direct Netty prototype `f1adba2`. This study does not compare with merged main. Run IDs use UTC. The two repeated heavy rows average per-run summaries in opposite orders, with other tests between pairs.

| Heavy query | Requests/s | p50 ms | p95 ms | Runs |
|---|---:|---:|---:|---|
| Default direct | 7,174 | 5.72 | 14.76 | 20261223-230233 |
| Fixed Reviews limit 2 | 7,271 | 4.46 | 17.50 | 20261223-231955, 20261224-004603 |
| Adaptive with FixedChannelPool | 6,995 | 4.23 | 19.13 | 20261223-231213 |
| Adaptive with a single queue | 7,330 | 4.47 | 17.28 | 20261223-232741, 20261224-003814 |
| Single queue with capacity probes | 7,325 | 4.63 | 16.92 | 20261224-002217 |

The single queue beat the fixed limit by 0.8% throughput. Its median was 0.2% higher and its p95 1.2% lower. The second pair differed by only 10 requests/s. There is no clear performance case for the extra complexity. Compared with the one default run, the single queue improved the median by 21.8% but raised p95 by 17.0%. On five products the single queue measured 16,945 requests/s, 1.39 ms p50 and 10.92 ms p95 (20261223-233525), versus 16,862, 1.40 and 11.06 ms with fixed Reviews limit 2 (20261223-234311).

The controller had no knowledge of subgraph names. In the two heavy single-queue runs, 312 of 320 sampled Reviews limits were two, the rest three. Around 61% of Reviews calls waited. The three other services had less than 0.1% waiting. In the five-product case Inventory also queued. Samples cover the last 20 reports per loop, roughly 100 seconds. The app tests, focused Spring integration suites and Checkstyle passed on each branch. Tests include queued cancellation, recovery, ceilings, explicit overload and probe rollback as applicable.

### When the downstream became slower

Only the diagnostic harness changed. The Reviews .NET middleware requested an extra four milliseconds of asynchronous delay from second 40 through 80, triggered by a test User-Agent. This simulated extra service time, not an overloaded server or a 429 response. We measured seconds 10–40, 50–80 and 90–120 separately. The intervening 10-second transitions are excluded. Each variant ran once. Use phase-specific metrics, never the aggregate rate.

| Variant | Before /s | Delayed /s | Delayed p50 ms | Delayed p95 ms | After /s | Run |
|---|---:|---:|---:|---:|---:|---|
| Default direct | 6,940 | 3,647 | 12.96 | 21.51 | 7,260 | 20261224-001426 |
| Fixed Reviews limit 2 | 6,903 | 1,599 | 29.72 | 39.81 | 7,252 | 20261223-235843 |
| Single queue | 6,898 | 1,848 | 28.35 | 37.99 | 7,239 | 20261223-235058 |
| Capacity probe | 6,968 | 2,773 | 18.99 | 24.26 | 7,296 | 20261224-000637 |
| Relative delay probe | 6,942 | 2,824 | 18.49 | 29.07 | 7,250 | 20261224-003013 |

The probes recovered some lost throughput, but even the fastest adaptive result trailed the default by 22.6% during the delay. Low limits left the gateway and subgraphs with idle CPU while requests waited for admission. The stable workload could not expose that weakness. No evidence here establishes safe behavior under sustained overload, low traffic, TLS, multiple replicas or live production traffic.

### Prototype references

- `perf/adaptive-subgraph-limit`, `df26b58`. Starts at up to eight calls. Every half second estimates excess concurrency from completed service time above the fastest local sample. Decreases when excess is high and increases under low excess with demand. Halves the limit on 429 or 503. Uses the original FixedChannelPool as well as an application queue.
- `perf/adaptive-single-queue`, `c852a77`. Moves admission to a single FIFO and uses SimpleChannelPool. Retains the permit during outstanding connects after cancellation. The prototype's queue size of 1,024 is an experimental bound. This is not a production recommendation.
- `perf/adaptive-capacity-probe`, `2b9efac`. Under sustained queueing tries one extra slot and reverts if completions do not improve by 5%. A short cooldown limits repeated probes.
- `perf/adaptive-delay-ratio`, `be76476`. Also compares the mean with the fastest window sample and probes sooner. The sample minimum is sensitive to operation mix. Do not port this rule as a default.

The archived benchmark variants and analysis script are in the sibling benchmark results directory under `20261223-230233/session`. None of these changes were merged. The instance was terminated and its volume deletion verified.

## Implementation sequence

### 1. Freeze the contract and isolate transport selection

- In the app module extract an internal transport for a single POST. Pass immutable request bytes, request-specific header application, the effective endpoint and the response limit. Return status and owned response bytes. Keep response metadata available internally if needed for parity. Keep operation serialization, GraphQL errors, JSON and JSONL decoding, batching probes and logging in DefaultSubgraphClient. Avoid a second parser or a second header pipeline.
- Preserve the public extension module and callers of existing constructors. DefaultSubgraphClientFactory owns selection for built-in clients. A Spring SubgraphClientFactory bean continues to replace it. Preserve SubgraphClientAdapter, TimeoutAwareSubgraphClient, DocumentProvider, UsageReporter, existing metrics and the inbound WebFlux route. Never require an extension to link Netty classes.
- Add a proposed per-subgraph transport setting with a documented default and validation during reload. Use the same choice for probes and real requests. Select on subscription, since the prototype tests ThreadExecutorMap when building the Mono. Cover subscription on a different thread and repeated subscriptions with different contexts. For supported off-loop calls assign a managed loop. Keep unsupported cases on the existing transport or reject an explicit incompatible setting before activation. Count and expose the selected path. Never switch transports to replay a request after a write.
- Deliver a refactor-only PR first. Run the existing client and Spring integration suites against the unchanged default. Prove equivalence for ordinary, aliased and variable-batched requests before enabling the new implementation.

### 2. Make channel ownership and cancellation explicit

- In DirectSubgraphTransport give one event loop ownership of every transition. Model waiting for a slot, connecting, writing, reading and terminated. Handle cancel before acquisition, while writing and after a response races a timeout. Permit a single terminal signal and a single return of each acquired slot. Handle a missing pipeline handler on a just-closed channel, failed write, synchronous customizer exception and rejected scheduling during shutdown.
- The prototype uses Integer.MAX_VALUE pending acquires and leaves cancelled waiters in the pool until acquisition. Bound the application queue, remove cancelled waiters promptly and share the remaining timeout budget across queueing, connect, write and response. Test a pool of one with a stalled request and many queued cancellations. Verify a fresh request succeeds immediately after release. Keep per-loop connection limits consistent with existing configuration.
- Return a channel only after a complete valid response when both sides allow keep-alive. Discard cancelled, truncated, upgraded and undecodable exchanges. Do not replay ambiguous POSTs. Add tests proving a mutation executes once under a disconnect. Test stale idle connections, 1xx, empty bodies, non-2xx GraphQL errors, redirects, chunked trailers, declared and streamed limits, malformed messages and remote closure.
- Keep one owned byte array for the parser. RawString can outlive a pooled buffer. Exercise a delayed response writer after channel reuse. Run focused tests with Netty leak detection enabled. Assert no cross-request data, outstanding leases or leaked buffers on cancellation and errors.

### 3. Manage resources through reload and shutdown

- The prototype creates pools per client and loop, with no explicit close path. Tie owned pools to the gateway definition lifecycle. Build a candidate generation, validate it and close its private resources if validation or probing fails. On successful atomic replacement, stop admitting requests to the old generation, let existing request leases finish, then asynchronously close its pools. Include a bounded shutdown deadline. Never close shared Spring or Reactor event loops, shared resolvers or extension-owned resources.
- Coordinate FeddiGatewayHolder, FeddiGatewayReloadService and the request entry point. A request holding the old gateway may still start another subgraph step. Counting individual HTTP calls alone can close its pool too early. Test reload during a multi-step query, repeated failed reloads, idle eviction and shutdown with queued requests. Check that open sockets, channel counts and retained generations return to baseline.

### 4. Keep the Spring and HTTP contracts observable

- Run HeaderForwardingIntegrationTest through a real server for each transport. Verify request mutation, header customizer precedence, isolation of credentials and trace headers, beforeCommit, status and body decoration, and error paths. Preserve context-dependent custom factories and cancellation when callers disconnect. Test tracing and security context across scheduler switches. The current filter test covers headers and body. Add status and error cases.
- Keep URI path and query encoding, IPv6 authority, default ports, Host and framing consistent. Do not forward hop-by-hop client headers. Test that customization cannot produce conflicting message lengths. Check what the existing client supplies by default, including User-Agent. Preserve TLS bundle settings, certificate and hostname validation, SNI and trust rotation. HTTP-only performance is not evidence for HTTPS. Keep TLS on the existing client until parity is independently demonstrated.
- Add bounded metrics by configured subgraph, transport and result category for acquires, pending requests, connections, failures, timeouts and fallback. Sample queue wait, write-to-first-byte and first-to-last-byte separately. Avoid user identifiers, credentials, queries and arbitrary URLs in labels or logs. Verify instrumentation overhead with sampling disabled.

### 5. Validate, release gradually and remove temporary duplication

- Run app tests, the full Spring integration suite, engine tests and Checkstyle on JDK 25. Run the project end-to-end suite with Docker before promotion. Reuse the same contract tests on both clients. Keep transport-specific cases focused on ownership and wire behavior.
- Re-run unprofiled AWS main versus candidate on the same host in both orders. Include the heavy query, five products and a representative TLS deployment. Confirm the chosen transport served the calls. Require correct payloads, no failed checks or dropped arrivals, and report p50, p95, p99, throughput, CPU/request and memory. Run a longer soak with reloads and cancellations. Stop early on correctness failures.
- Start with opt-in staging traffic, then a limited canary. Treat a repeatable matched-load median regression or increases in errors, queued requests, timeouts or retained connections as a rollout blocker until explained. Revert the setting and reload to drain direct pools. Verify the old path serves new requests. Keep an immediate rollback available while the canary runs.
- Only propose a default change after a separate review of latency, TLS coverage, reliability and maintenance cost. Remove experimental switches and redundant paths once compatibility permits. Keep the SPI and all Spring hooks stable. No release is authorized by this handoff.
