# Execution experiments after PR #142

Start from `d47072a` (includes PR #142). Use the pinned ChilliCream harness `98a624a` on staging, Fusion 16.8.2
.NET 11 Native AOT as the external reference and fresh feddi controls on the same host. Target lower gateway CPU
per successful request and higher throughput while preserving GraphQL output, subgraph calls and tail latency.

## Outcome

Leave all five prototypes on their experiment branches. The writer had a small constant-load signal,
but the other workloads did not corroborate a throughput gain. A shared mutable slot hint and an additional
scalar path need stronger justification before adoption. The engine work is available on
`perf/execution-session` for further investigation. No change to the main branch is recommended.

| Workload | Main RPS | Writer RPS | Difference | Main → writer p95 |
|---|---:|---:|---:|---:|
| Constant, median of three | 5,393 | 5,419 | +0.48% | 23.42 → 23.14 ms |
| Fixed latency | 2,328 | 2,321 | −0.30% | 26.87 → 27.01 ms |
| Burst | 4,549 | 4,547 | −0.04% | 128.64 → 129.84 ms |
| Five distinct products | 13,356 | 13,307 | −0.37% | 11.77 → 10.55 ms |

Each workload other than constant has one measurement per build. Small differences in either direction
are inconclusive. Only constant mode used Fusion in this session. The writer median was 3.3% below
Fusion's single measurement.

## Sequence

1. Compile response field access. Specialize the common plain object path, check every predicted index against
   the actual response key, and fall back for reordered fields, missing values and type-dependent selections.
2. Fuse traversal with entity selection. Avoid building intermediate lists or repeated walks. Keep type and
   requirement checks, mutation ordering and the merge lock.
3. Read predictable subgraph fields into their destination slots. Validate observed keys and retain the generic
   parser for unexpected ordering, aliases, escapes, errors and custom clients.
4. Evaluate reusing raw JSON for completed subtrees. Only pass through bytes when the selected shape, field
   order, null propagation and absence of subsequent merges can be established. Check coverage first.
5. Evaluate request-scoped storage for transient work. Bound the lifetime and size. Do not retain request
   objects across requests or pool mutable response data across asynchronous consumers.

## Decision rules

- Test each candidate on a separate commit against the last retained build. Use the existing engine fixtures
  and compare the serialized heavy query with the monolith. Add targeted regression coverage for new behavior.
- Screen in constant mode after warmup. Discard clear losses and changes with no signal. Repeat promising
  or ambiguous gains, usually up to three runs, with matched controls. Check gateway CPU per request, p95,
  peak RSS, k6 and subgraph saturation. Separate JFR diagnostics from comparisons.
- Check the cumulative build on fixed latency, burst and a shallow workload with distinct products.
  Run full correctness tests before recommending changes. Record failed trials and unmeasured risks.
- Use the staging launch template and keep the instance for this session only. Verify source SHAs,
  the Fusion native binary, k6 checks and HTTP failure rates. Fetch artifacts before terminating the instance.

## Measurements

The December 21 UTC session uses a fresh `c6a.4xlarge` host. Each measured run follows warmup. k6 used
about 95–98% of its assigned CPU. The small differences here may change with host or query shape.
Gateway CPU per request is the average utilization fraction times four logical CPUs divided by RPS.
The [run log](06-progress-log.md#execution-experiments-after-pr-142) identifies each archive.

| Constant workload | Measured RPS | Median RPS | Median gateway CPU ms/request | Median p95 ms |
|---|---|---:|---:|---:|
| Fusion 16.8.2 AOT | 5602 | 5602 | 0.563 | 18.73 |
| Main `d47072a` | 5393, 5389, 5403 | 5393 | 0.674 | 23.42 |
| Response writer `a8705da` | 5432, 5411, 5419 | 5419 | 0.668 | 23.14 |
| Writer + fused traversal `e2c3226` | 5402 | 5402 | 0.669 | 23.17 |
| Writer + key prediction `331105f` | 5460, 5407, 5430 | 5430 | 0.667 | 23.29 |

### Response writer

The writer compiles which fields can skip path construction when a scalar is present and non-null.
Each selection remembers the last successful compact-map slot. A read validates the key before using the
slot, so changes in field order and hints written by other requests fall back to the ordinary lookup.
This specializes response writing only. Parsing and merging continue to use ordinary maps.

The writer's three runs exceeded all three controls, with a 0.48% difference in medians. This is a
small signal on one host. Treat the CPU and latency changes as supporting measurements.

### Traversal and parser

Traversal visited each target, checked its type and requirements, and grouped it immediately. Removing
the intermediate target lists did not improve the screen. The prototype still walks from the root.
Registering future targets during merges would require invalidation when another step updates the path.

The parser cached predicted JSON key prefixes from the subgraph operation. It checked the actual bytes
and reverted to generic parsing after a mismatch. It still built intermediate objects. The initial gain
shrank to 0.2% over the writer alone in the three-run median. We excluded this cache and the traversal
change. Direct parsing into final slots would require a different boundary between the client and executor.

### Raw response coverage

A local probe compared each final object or array with serialized simulated subgraph bodies, counting
non-overlapping matches. Matching content provides an upper bound for that fixture. It does not establish
that bytes can actually be reused. The heavy fixture had 2 matching bytes out of 24,818. The shallow
five-product fixture had 384 out of 910. The experimental writer therefore checks complete flat objects
with contiguous string values and validates every key, separator and source range after merging.

Passthrough (`8484e18`) reached 13,493 RPS in the shallow query, up 1.4% from the writer alone.
Gateway CPU per request rounded to 0.266 ms for both builds. On the nested workload the extra checks
cost more than they saved in the single screen (5,379 RPS, 0.679 ms). We did not adopt the specialization.

### Response-local storage

The arena prototype (`ae48367`) uses two arrays per page, with independent slices for up to 16 parsed maps.
When an object outgrows its slice it detaches into private arrays. Small payloads stay on the original path.
A retained map can keep its whole page alive. Check allocation and peak memory as well as CPU before adopting it.

The nested query measured 5,393 RPS, 0.675 ms gateway CPU per request and 1,318 MiB peak RSS.
This is within the observed control range for throughput and RSS. The single screen provides no evidence
of an improvement. It did not measure allocated bytes per request.

## Validation and limits

All 20 k6 summaries passed checks with zero HTTP failures. The full local suite on `a8705da`
passed 2,368 tests with one skipped. A subsequent engine and Checkstyle run also passed with an added
concurrency test sharing one shape across 1,000 writes. Each prototype passed engine tests and Checkstyle.
The parser also passed application unit and integration tests.

These trials screen incremental implementations. They leave open the larger architectural questions of
shared final storage across parser and executor, registering dependent targets as earlier steps merge,
and avoiding materialization entirely for eligible subtrees. A useful next measurement would separate
slot hints from the scalar fast path on a workload with more load-generator headroom.
