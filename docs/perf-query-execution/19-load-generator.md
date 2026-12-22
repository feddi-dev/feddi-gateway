# Load generator capacity, December 21, 2026

The standard two-thread k6 allocation limited throughput for both gateways. Use four k6
hardware threads for internal performance comparisons with this workload. Keep the original
profile for comparisons with published benchmark results and label the profiles separately.

## Controlled comparison

One c6a.8xlarge in AWS staging, benchmark `98a624a`, main `8b3c0c2` with default launcher,
Fusion 16.8.2 .NET 11 Native AOT, .NET subgraphs, 50 virtual users, 120 seconds of constant
load per measurement. The host exposes 16 pairs of sibling threads. System threads were
0 and 16, gateway 2–3 and 18–19, subgraphs 4–7 and 20–23. k6 used 1 and 17, then added
8 and 24, a second physical core. Each gateway stayed warm through its pair. Fusion ran
the wider allocation first to reduce the risk of a common run-order effect.

| Gateway | k6 threads | Requests/s | k6 CPU | Gateway CPU | Subgraph CPU | p50 ms | p95 ms | Gateway CPU ms/request |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| feddi | 2 | 5,476 | 97.2% | 88.6% | 84.3% | 7.05 | 21.94 | 0.647 |
| feddi | 4 | 6,102 | 59.6% | 98.7% | 88.2% | 4.59 | 22.68 | 0.647 |
| Fusion | 4 | 6,577 | 63.4% | 96.2% | 90.0% | 6.46 | 14.83 | 0.585 |
| Fusion | 2 | 5,636 | 98.7% | 79.9% | 83.3% | 7.44 | 18.70 | 0.567 |

Doubling k6 capacity increased feddi throughput 11.4% and Fusion throughput 16.7%.
The measured feddi shortfall relative to Fusion grew from 2.8% to 7.2%. At four threads
both gateways were near CPU saturation and k6 had headroom, so we stopped before eight.
Feddi p95 increased under the higher achieved throughput. This closed-loop comparison
does not measure latency at equal request rates.

One observation per configuration supports the capacity decision. Exact gaps and small
latency differences need more evidence. Earlier two-thread results may understate throughput
gains. Use fresh controls on four threads for promising candidates with lower CPU per request.

All four measurements passed response checks with zero HTTP failures and dropped iterations.
Use individual metadata and summaries in the local benchmark archive `20261222-001736`.
The standard aggregate combines different allocations. The archive includes `capacity.csv`,
`placement.json` and the temporary harness modifications. No shared benchmark defaults changed.
