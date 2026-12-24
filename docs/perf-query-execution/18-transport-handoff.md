# Feddi gateway transport experiments

Handoff for Claude • December 23, 2026 • `feddi-dev/feddi-gateway`

**Start with [the production plan and p50 investigation](19-netty-production-plan.md).** The original benchmark results below remain useful context. It includes the Reviews concurrency mitigation, its p95 tradeoff and release criteria.

[Fourteen additional AWS runs](19-netty-production-plan.md#adaptive-concurrency-study) tested fixed and automatic subgraph concurrency limits. Keep automatic enforcement experimental.

## Goal and current state

Find a general improvement to throughput and latency for GraphQL federation while keeping Spring Boot, WebFlux and user extension beans intact. PR #145 is merged. Use `fac1dad63bba5c02c085769ea5e2a92895b0cec2` as the control. The three experiments share a test-only commit `75a5a05` on top of that control. They are independent until a gain is confirmed.

**Status.** All three experiments finished. The host and volume are gone. Start with the results and recommended follow-up below. The direct transport is a prototype.

| Experiment | Branch | What changed |
|---|---|---|
| 1 | `perf/context-boundary` at `ede73ce` | Move the per-call Reactor subscriber context cache from DefaultSubgraphClient to the outside of TimeoutAwareSubgraphClient. Test whether the timeout chain benefits from the same cache. |
| 2 | `perf/static-http-headers` at `5374e31` | Set default JSON headers when configuring the Reactor Netty client. Keep batch Accept, forwarded headers and bean overrides request-specific. |
| 3 | `perf/netty-subgraph-prototype` at `f1adba2` | Test direct Netty HTTP/1.1 with one pooled channel per in-flight request on the caller's event loop. Keep HTTPS and off-loop calls on Reactor Netty. Share the response parser, request header logic and timeout wrapper. |

## Why these three

AWS JFR run `20261222-210516` on merged main yielded 12,730 execution samples in 100 seconds. Of 4,061 Reactor and Netty leaf samples, the nearest Reactor Netty HTTP frame was client-side for 2,515, server-side for 715 and absent for 831. This indicates where to investigate. It does not predict the possible speedup. InnerOperator.currentContext was 2.48% of all samples. An older attempt to collapse Reactor operators was flat. GC pauses occupied 0.18% of the window.

The indexed JSON prototypes, list writing and one-pass lookup traversal showed no throughput gain over #145. Avoid rerunning those ideas without new evidence. See [the profiling log](https://github.com/feddi-dev/feddi-gateway/blob/perf/profile-after-145/docs/perf-query-execution/06-progress-log.md#aws-profile-after-pr-145-december-22-2026).

## Compatibility requirements

- Keep the inbound functional endpoint and WebFlux filter chain. A Spring WebFilter must be able to mutate the request and decorate the final HTTP response, including status, headers and body. HeaderForwardingIntegrationTest exercises authorization, a beforeCommit header and a rewritten JSON body.
- Retain the public SubgraphClientFactory and SubgraphRequestHeaderCustomizer beans. Keep request-specific authorization, user agent, trace headers, Reactor context, error responses, metrics, timeouts and cancellation. A client-facing response decorator operates on serialized bytes. A dedicated structured GraphQL response hook is outside this experiment.
- Exercise single requests, aliases, variable batches, JSON lines, oversized bodies with and without a declared length, TLS bundles, cancellation and reuse. Preserve limits and connection ownership. Avoid retaining a pooled response buffer in RawString.
- Experiment 3 is exploratory. Before production review, check stale connections, DNS and TLS parity, idle pool cleanup on reload, cancellation while queued, HTTP framing, retries, observability and fallback behavior. Do not ship duplicate transport implementations solely for a benchmark.

## Reproduction

Read `CLAUDE.md` in the gateway and `../feddi-repo/load-testing/CLAUDE.md`. Use JDK 25. Local tests verify correctness only.

```bash
cd gateway
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
./gradlew --max-workers=2 --no-parallel :app:test :app:integrationTest \
  --tests '*HeaderForwardingIntegrationTest' --tests '*GraphQLEndpointIntegrationTest' \
  :app:checkstyleMain :app:checkstyleTest :app:checkstyleIntegrationTest --continue
```

Use the merged four-thread k6 benchmark scripts. In this session the harness checkout is `/private/tmp/feddi-k6-profile/load-testing/feddi-gateway-benchmark-infra`. The durable checkout is `../feddi-repo/load-testing/feddi-gateway-benchmark-infra`. Run the commands below from a harness directory after checking for an active run. Use the full pushed SHA for each build.

```bash
./scripts/status.sh
./scripts/bench.sh --gateways feddi --keep-running --feddi-ref "$SHA"
# After fetching and verifying all results for this session
./scripts/stop.sh "$INSTANCE_ID"
./scripts/status.sh
```

Use staging only. If SSO expires, have the user renew `aws sso login --profile feddi-staging`. A failed AWS status check can print an empty instance list. Check for errors. Verify termination and root volume deletion after the session. Keep raw recordings and generated data out of Git. Archive results under the durable harness's results directory and update the gateway progress log and sibling `load-testing/gateway-rps-plan.md`.

## Decision rules

Use the same c6a.8xlarge, benchmark `98a624a`, four gateway threads, eight subgraph threads and four k6 threads. Start with the heavy query, 50 users, 120 seconds warm-up and 120 seconds measured. Compare unprofiled throughput, p50, p95, estimated CPU/request, RSS, errors, checks and dropped iterations. Estimated CPU ms/request equals 40 times the average gateway CPU percentage divided by requests/s.

Stop clear losses early. Repeat promising or ambiguous results in reverse order. Validate a credible winner with the five-product query and check tail latency before stacking another change. No fixed minimum gain is required. Weigh the maintenance burden of a new transport. If comparison with Fusion is needed, use only Fusion 16.8.2 .NET 11 Native AOT. No merge or release without further instruction.

## Results

All three branches passed app tests, the two Spring integration suites and Checkstyle. The direct transport also passed focused checks for oversized responses with and without Content-Length, cancellation and reacquisition with one connection slot.

## AWS transport results (December 23, 2026)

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

1. Tracing and capacity checks are complete. Revalidate the per-destination limit against equally tuned main. Avoid a global default based on one query.
2. Review the experimental transport before productizing it. Test idle connection races, cancellation while queued, stale sockets, reload cleanup, body limits, HTTP framing and response errors. Preserve TLS bundles, telemetry, Reactor context and custom Spring beans. Avoid blanket retries of mutations.
3. Confirm the new path with a counter in a diagnostic build. Repeat five products in reverse order and cover a realistic TLS deployment before extrapolating. The existing HTTPS fallback does not exercise direct Netty.

The host was terminated and its root volume deletion verified. No production changes were merged.
