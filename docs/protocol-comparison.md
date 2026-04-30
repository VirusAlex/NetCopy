# HTTP vs TCP — protocol comparison

NetCopy ships two interchangeable data-plane protocols. This document is
the home of the quantitative comparison between them. The numbers below
are produced by task **V5 — protocol comparison** and are placeholders
until that pass runs.

## What we are measuring

The same workload runs back-to-back over both protocols, on the same two
hosts, with the same chunk plan. Each row in the table below should report
median and p95 of three runs.

- **Throughput**: useful payload bytes per wall-clock second, averaged over
  the whole transfer.
- **Time to first byte (TTFB)**: from `POST /api/transfers` accepting to the
  first `ChunkCompleted` ProgressEvent.
- **CPU time**: server-side and client-side `getrusage` deltas, normalised
  per GB transferred.
- **Connection count**: peak concurrent sockets the data plane opened.
- **Behaviour under loss**: same transfer with `tc qdisc add ... netem
  loss 1%` applied to the receive interface — does the protocol recover
  cleanly, and what is the throughput delta.

## Test workloads

| ID | Description |
|---|---|
| W1 | One 32 GB file (large-chunk path) |
| W2 | 1000 small files of ~64 KB each (small-chunk path, file-parallelism dominates) |
| W3 | Mixed: 4 GB ISO + 50 MB of small docs (typical real-world mix) |
| W4 | W1 again, but with `--file-parallelism=1 --chunks-per-file=1` (single-stream baseline) |

Each workload runs once over HTTP (`--tcp-port 0` on the server side) and
once over TCP (`protocol: "tcp"` in the transfer request).

## Results — placeholder

Filled in by V5.

| Workload | Protocol | Throughput (MB/s) | TTFB (ms) | Server CPU (s/GB) | Peak conns | Loss 1% throughput |
|---|---|---|---|---|---|---|
| W1 | HTTP | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W1 | TCP  | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W2 | HTTP | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W2 | TCP  | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W3 | HTTP | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W3 | TCP  | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W4 | HTTP | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |
| W4 | TCP  | _TBD_ | _TBD_ | _TBD_ | _TBD_ | _TBD_ |

## Provisional reasoning

Until V5 produces real numbers, the design intuition is:

- **W1 (one big file)**: the two protocols should be within a few percent.
  Both are dominated by `FileChannel.transferTo` on the server and direct
  `pwrite` on the client; the framing overhead is amortised across multi-MB
  chunks.
- **W2 (many small files)**: TCP should win materially. HTTP pays a full
  request/response round-trip per chunk, plus header parsing; TCP reuses
  one connection and sends only an 8-byte `REQUEST` frame per chunk.
- **W3 (mixed)**: closer to W1 by byte count; closer to W2 by request count.
  Expect TCP to be modestly ahead.
- **W4 (single stream)**: both protocols saturate one TCP flow; the
  bottleneck is the kernel and the NIC, not the framing.

## Reproducing the benchmark

V5 will publish a script under `verify/V5/` that drives both daemons in
the same JVM (or two JVMs on the same host) using a tmpfs receive root
to factor out disk speed. Until then, reproduce by hand:

1. Start two daemons with identical flags except `--port`, `--tcp-port`,
   and roots. Pin the JVM with `-XX:ActiveProcessorCount=N` if you want
   to compare across CPU budgets.
2. Pre-generate the workload under one daemon's `--shared-root`.
3. From the UI on the other daemon, plan a transfer, then start it twice
   in a row — once with protocol HTTP, once with TCP. Record the
   `TransferCompleted` event's `totalDurationMs` and `avgThroughputBps`.
4. For loss runs: `sudo tc qdisc add dev <iface> root netem loss 1%`.
   Don't forget to `tc qdisc del` afterwards.
