# Execution experiments after PR #142

Start from `d47072a` (includes PR #142). Use the pinned ChilliCream harness `98a624a` on staging, Fusion 16.8.2
.NET 11 Native AOT as the external reference and fresh feddi controls on the same host. Target lower gateway CPU
per successful request and higher throughput while preserving GraphQL output, subgraph calls and tail latency.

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
