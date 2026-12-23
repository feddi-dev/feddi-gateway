# From the Netty prototype to a production subgraph client

Claude handoff • December 23, 2026 • `feddi-dev/feddi-gateway`

## Decision

Keep the current Reactor Netty client as the default during validation. The direct HTTP/1.1 prototype is worth developing behind an opt-in setting. The median improved at equal scheduled rates through 6,100 requests/s and at 25 concurrent users, but worsened at 50. Instrument the wait before the first byte before changing scheduling. A throughput gain alone does not settle the latency tradeoff.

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

**Next diagnostic before changing scheduling.** In a separate build, sample a small fraction of requests on both transports. Use a monotonic clock at gateway entry, each pool acquire start and end, request flush, first response headers, last response byte, completion of parsing, merge and final write. Include event-loop delay and downstream outstanding calls per destination. Correlate on the request's critical path, since parallel subgraph durations overlap. Compare those segments for median and slow requests at 25 and 50 users. Check for overhead with sampling disabled. If pool wait grows, inspect queue discipline. If flush-to-headers grows, isolate subgraph saturation with a controlled downstream. If loop delay grows, test dispatch fairness. Change one factor at a time and retain the 50-user median as an explicit release check.

The six diagnostics passed all HTTP and GraphQL checks. The two arrival-rate runs had the drops listed above. The durable archive under the sibling benchmark results folder contains the session scripts in `20261223-172110/session`. Restore each pair of scripts under the harness's scripts and remote directories using its original name. The custom k6 metrics are required to analyze these runs.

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
