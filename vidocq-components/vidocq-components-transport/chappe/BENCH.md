# BENCH.md — chappe

Performance measurements history. Convention: see `vidocq-workspace/AGENTS.md` (workspace root).

Every published figure (README, commit, post) must point to an entry here. Older shootout and in-process results are in `BENCHMARKS.md`.

---

## BENCH-20270102-01 — How long a write waits for a slow reader, and what a probe or a smaller send buffer costs

- **Date**: 2027-01-02
- **Commit**: the branch `fix/chappe-write-timeout-progress` (the tool, `chappe-bench/tools/WriteWakeup.java`, runs on the
  JDK alone and measures the socket, not Chappe)
- **JVM**: Temurin 25 (`openjdk version "25" 2025-09-16 LTS`, build 25+36-LTS)
- **Hardware**: AMD Ryzen 7 5800H, 16 threads, 28 GiB, Linux 6.8.0-138 (Ubuntu), loopback (MTU 65536);
  `net.ipv4.tcp_wmem = 4096 16384 4194304`, `net.ipv4.tcp_rmem = 4096 131072 6291456`, `net.core.wmem_max =
  net.core.rmem_max = 212992`. A workstation in use, with two CI virtual machines running.
- **Purpose**: BUG-20270102-07. A blocking write of a virtual thread parks until the kernel reports the socket
  writable, which Linux does only once about a third of a full send buffer is free; measure that wait, the options
  to shorten it, and their cost.
- **Exact commands**, from the Chappe folder (`T=chappe-bench/tools/WriteWakeup.java`):
  ```bash
  java -Dmib=16 -Dnap=100 -Dprobe=0 $T write              # 16 KiB writes, reader 64 KiB / 100 ms (640 KiB/s)
  java -Dmib=16 -Dnap=100 -Dprobe=0 -Dchunk=1024 $T write # the same in 1 KiB writes
  java -Dmib=16 -Dnap=100 -Dprobe=100 $T write            # probe every 100 ms (also -Dprobe=20)
  java -Dmib=16 -Dnap=100 -Dsnd=212992 $T write           # SO_SNDBUF capped at net.core.wmem_max
  java -Dmib=6 -Dnap=1000 -Dprobe=0 $T write              # reader 64 KiB / s (also -Dprobe=1000, -Dprobe=250)
  java -Dmib=4096 -Dnap=0 $T write                        # reader flat out (also -Dprobe=100, -Dsnd=212992, -Dsnd=65536), x 3
  java -Drate=<2|4|8|16|32> -Dprobe=1000 -Dsecs=150 $T trickle   # the five in parallel
  java $T stalled
  java -Dprobe=0 $T stream; java -Dprobe=100 $T stream    # java.net.Socket output stream
  ```

### The longest write call, reader at 640 KiB/s, 16 MiB

| Writes | Longest write call |
|---|--:|
| 16 KiB, no probe | 2,271 ms (2,211 ms on a second run) |
| 1 KiB, no probe | 2,267 ms |
| 16 KiB, probe every 100 ms | 201 ms |
| 16 KiB, probe every 20 ms | 166 ms |
| 16 KiB, `SO_SNDBUF` 212,992 (the kernel holds 416 KiB) | 302 ms |
| `java.net.Socket` stream, 16 KiB, no probe / probe every 100 ms | 2,250 ms (2,271) / 202 ms (201) |

Splitting the writes changes nothing: the kernel's threshold is on the buffer. The total time is the reader's
(25.7 s for 16 MiB) in every row.

### The longest write call, reader at 64 KiB/s, 6 MiB

| Probe | Longest write call | Total |
|---|--:|--:|
| none | 22,008 ms | 96,081 ms |
| every 1,000 ms | 1,000 ms | 96,077 ms |
| every 250 ms | 1,755 ms | 96,073 ms |

### A reader slower still, probe every second, 150 s: the client's receive-window step

| Reader | Longest write call | Longest call × rate |
|---|--:|--:|
| 2 KiB/s | 62,033 ms | 124 KiB |
| 4 KiB/s | 31,018 ms | 124 KiB |
| 8 KiB/s | 16,009 ms | 128 KiB |
| 16 KiB/s | 8,005 ms | 128 KiB |
| 32 KiB/s | 4,002 ms | 128 KiB |

With the probe the wait is what the client's kernel lets through, about 128 KiB at a time (its receive buffer left to
autotuning). With a receive buffer set to 212,992 bytes before connecting, no call waited over 250 ms at 8 KiB/s
(40 s, probe every 250 ms). Without the probe, at 8 KiB/s the write parked once the buffers filled and had not
returned 45 s later.

### A reader that stops: probes every 100 ms for 6 s

No write returned after the first second of the stall; the last one returned 5.8 s before the end. The probe gives no
false progress: the retried write finds no room and parks again.

### Throughput with a reader that keeps up, 4 GiB flat out (MiB/s, three runs)

| Send buffer | Probe | Runs |
|---|---|---|
| autotuned | none | 2,499.1 / 2,470.4 / 2,443.9 (2,463.0 on a fourth) |
| autotuned | every 100 ms | 2,480.9 / 2,509.8 / 2,469.0 (2,471.9 on a fourth) |
| 212,992 | none | 2,517.5 / 2,494.5 / 2,425.1 |
| 65,536 | none | 2,446.8 / 2,356.7 / 2,412.2 |

No write waits there, so the probe never runs. A smaller send buffer costs nothing on loopback, whose round trip is a
few microseconds; on a real link a connection sends at most its buffer per round trip: 416 KiB is about 4 MiB/s at
100 ms, whatever the link.

### Delta

First entry for this measurement. The choice made for BUG-20270102-07: the probe, with no cap on the send buffer.

---

## BENCH-20261229-01 — The WebSocket frame codec, before and after it serves a client too

- **Date**: 2026-12-29 (16:18 to 16:23)
- **Commits**: before, `7cfe649c38` (main) with the benchmark alone; after, the branch `feat/websocket-client`
- **JVM**: Temurin 25 (`openjdk version "25" 2025-09-16 LTS`)
- **Hardware**: Apple M5 Max, 18 cores, macOS (Darwin 27.2.0). A workstation in use, load average about 7: the two builds ran in turn, four times each, so that the rest of the machine weighs on both.
- **Exact commands**, on the class path of each build:
  ```bash
  java --enable-preview -cp <build> org.openjdk.jmh.Main WebSocketEchoBench -bm sample -f 1 -wi 3 -w 1 -i 5 -r 2   # x 4, in turn
  java --enable-preview -cp <after> org.openjdk.jmh.Main FrameMaskingBench -f 2
  ```
- **Purpose**: the server must pay nothing for the client (Foy's `WEBSOCKET.md` §10.10).

### The server: one message echoed over loopback, one connection (µs, the four runs)

| Message | Build | mean | median | p99 |
|---|---|---|---|---|
| 64 B | before | 25.56 25.78 24.95 25.72 | 23.81 23.65 23.26 24.00 | 65.9 72.1 64.4 64.6 |
| 64 B | after | 25.57 24.87 25.24 26.05 | 23.78 23.14 23.65 24.03 | 65.5 62.0 61.2 67.2 |
| 64 KiB | before | 82.75 84.69 80.01 80.25 | 78.46 77.82 76.42 76.67 | 163.3 188.8 156.7 154.1 |
| 64 KiB | after | 82.41 79.49 80.49 79.96 | 77.44 76.03 76.93 76.42 | 171.5 152.1 155.8 152.8 |

Mean of the runs: 25.50 then 25.43 µs, 81.9 then 80.6 µs. The difference is smaller than the spread between two runs of one build: no change. One message is in flight at a time, so the throughput of the connection is the inverse of the mean, about 39 200 and 12 300 messages a second.

### The client: one frame written to a channel that drops it (ns)

| Benchmark | 64 B | 64 KiB |
|---|--:|--:|
| `serverFrame`: header, payload as it is | 1.03 ± 0.03 | 1.98 ± 0.05 |
| `clientFrame`: key, copy, mask | 53.5 ± 3.0 | 2 015 ± 37 |
| `key`: `SecureRandom.nextInt()` alone | 47.5 ± 1.7 | 46.6 ± 1.8 |

The key is most of the cost of a small frame, the copy and the mask that of a large one (about 32 GB/s). Both are small next to a message's way through the socket.

---

## BENCH-20261026-01 — Shootout noise band, ten identical runs of 0.4.0-RC1

- **Date**: 2026-10-26 (12:21 to 15:52 UTC)
- **Commit**: 2116835 (main, after 0.4.0-RC1)
- **JVM**: Temurin 25.0.4.1+1-LTS (chappe-native: GraalVM CE 25-ol9)
- **Hardware**: Intel Core i7-8700B (6 cores, 12 threads) / 32 GB RAM, host `macuntu`, Docker 29.9.2 over the `macuntutailscale` context
- **OS**: Linux 5.15.0-191-generic
- **Host state**: bench window open (Vidocq/ci `bench-window`): CPU governor `performance`, turbo off (`no_turbo=1`), the CI runners and their Docker-in-Docker containers stopped. No measurement was flagged `disturbed` (foreign CPU stayed under 25 % of one CPU).
- **CPU sets**: servers `0,6,1,7,2,8,3,9`, wrk2 client `4,10,5,11` (disjoint physical cores, CHAPPE-041)
- **Exact command** (repeated ten times, results of each run copied apart):
  ```bash
  ./chappe-bench/docker/run-remote.sh shootout
  ```
  wrk2 `cylab/wrk2@sha256:9c3fe08c62b8890de2be07014a96d2128f88fee210f02cc9411bef60e125662f`, 4 threads, 100 connections, 30 s per rate after 10 s of warmup, rates 50000 100000 200000, fresh container per rate. Targets: Jetty 12.0.21, Helidon SE 4.2.2, Netty 4.2.6.Final, Vert.x 4.5.16, JDK `com.sun.net.httpserver`, nginx 1.27-alpine, Go net/http 1.24, each answering `GET /` with 2 bytes.
- **Purpose**: nothing changes between the ten runs, so every spread is measurement noise. It sets the threshold of a regression alert (workspace ADR 0001, P0).

### p99 latency at 50 000 req/s (ms)

| Server | median | min | max | spread | runs < 10 ms | the ten p99 values, run 1 to 10 |
|---|--:|--:|--:|--:|--:|---|
| jetty | 2.08 | 2.03 | 2.09 | 3 % | 10/10 | 2.03 2.06 2.08 2.09 2.09 2.07 2.07 2.09 2.05 2.08 |
| netty | 2.08 | 2.04 | 2.11 | 3 % | 10/10 | 2.09 2.04 2.10 2.10 2.04 2.11 2.08 2.04 2.04 2.09 |
| jdk | 2.09 | 1.99 | 2.14 | 7 % | 10/10 | 2.09 2.09 2.07 1.99 2.12 2.10 2.08 2.10 2.14 2.07 |
| nginx | 2.10 | 2.06 | 2.12 | 3 % | 10/10 | 2.06 2.12 2.09 2.08 2.08 2.12 2.10 2.10 2.10 2.11 |
| helidon | 2.16 | 2.12 | 2.21 | 4 % | 10/10 | 2.17 2.21 2.15 2.19 2.16 2.16 2.16 2.17 2.12 2.12 |
| chappe-jvm | 2.24 | 2.15 | 2.29 | 6 % | 10/10 | 2.25 2.25 2.27 2.19 2.19 2.29 2.23 2.23 2.24 2.15 |
| go | 2.25 | 2.22 | 2.30 | 4 % | 10/10 | 2.24 2.26 2.24 2.30 2.27 2.23 2.27 2.28 2.25 2.22 |
| chappe-native | 3.19 | 3.10 | 3.37 | 8 % | 10/10 | 3.25 3.29 3.12 3.17 3.37 3.18 3.14 3.20 3.22 3.10 |
| vertx | 4.57 | 3.23 | 6.58 | 73 % | 10/10 | 3.87 4.11 6.58 4.69 5.06 3.23 4.44 4.82 5.03 3.38 |

### p99 latency at 100 000 req/s (ms)

| Server | median | min | max | spread | runs < 10 ms | the ten p99 values, run 1 to 10 |
|---|--:|--:|--:|--:|--:|---|
| nginx | 2.48 | 2.38 | 2.62 | 10 % | 10/10 | 2.42 2.45 2.56 2.51 2.43 2.61 2.40 2.38 2.62 2.57 |
| netty | 2.63 | 2.49 | 2.74 | 10 % | 10/10 | 2.70 2.74 2.49 2.65 2.72 2.61 2.57 2.74 2.57 2.50 |
| jetty | 2.65 | 2.55 | 2.80 | 9 % | 10/10 | 2.76 2.64 2.80 2.65 2.55 2.65 2.56 2.56 2.67 2.61 |
| jdk | 3.04 | 2.74 | 5.76 | 100 % | 10/10 | 2.91 4.55 3.01 3.04 5.76 2.89 3.03 3.62 3.18 2.74 |
| helidon | 3.33 | 2.89 | 4.79 | 57 % | 10/10 | 3.24 3.32 3.66 2.89 3.43 3.65 3.35 3.26 4.79 3.04 |
| go | 4.06 | 3.28 | 9.85 | 162 % | 10/10 | 4.17 9.85 3.96 6.78 4.91 3.35 3.28 3.79 5.19 3.52 |
| chappe-jvm | 5.39 | 4.15 | 8.56 | 82 % | 10/10 | 8.56 5.45 5.33 7.78 5.14 4.85 7.79 4.73 4.15 6.46 |
| chappe-native | 7.60 | 6.45 | 14.43 | 105 % | 6/10 | 14.43 6.84 12.63 6.68 6.45 11.12 6.52 8.30 6.89 12.68 |
| vertx | 9720 | 9150 | 11210 | 21 % | 0/10 | 9150 11210 10530 10400 9270 9890 9310 9340 9550 10160 |

Vert.x does not sustain 100 000 req/s: its p99 is about 9.7 s and it reaches about 67 700 req/s.

### Throughput reached when 200 000 req/s are asked

None of the servers sustains this rate (p99 above 4 s everywhere).

| Server | achieved req/s, median | min | max |
|---|--:|--:|--:|
| jetty | 171559 | 167509 | 174450 |
| nginx | 167498 | 165347 | 169824 |
| netty | 163586 | 159545 | 166286 |
| helidon | 162524 | 156673 | 165435 |
| jdk | 161260 | 155944 | 164757 |
| chappe-jvm | 156442 | 149379 | 163579 |
| go | 145841 | 141949 | 148137 |
| chappe-native | 139856 | 134364 | 143335 |
| vertx | 67222 | 64415 | 71168 |

- **Comparison vs previous run**: first run of this protocol. The 2026-10-26 run 1 is also the first with CPU sets derived from the host topology and the interference watch.
- **Notes**:
  - At 50 000 req/s the p99 spread is 3 to 8 % for every server except Vert.x (73 %). A regression alert on this figure can use a threshold of about 15 %.
  - At 100 000 req/s, close to the saturation knee, the spread reaches 160 % (Go, 3.3 to 9.9 ms). A single run proves nothing at this rate: use the median of at least five runs.
  - chappe-native holds p99 under 10 ms in 6 runs out of 10 at 100 000 req/s, so its "max sustained at strict SLA" flips between 50 000 and 100 000 from one run to the next.
  - At 100 000 req/s the median p99 of chappe-jvm (5.39 ms) and chappe-native (7.60 ms) is above Jetty, Netty and nginx (2.48 to 2.65 ms). The gap is larger than the noise.
  - The rate grid (50, 100, 200 thousand) is too coarse to find the maximum sustained rate: the knee is between 100 000 and 200 000 req/s. The next run needs steps of 20 000 in that range.
  - This is a 2-byte `GET /` over keep-alive connections on a loopback bridge. It says nothing about real handlers, TLS, request bodies, HTTP/2, slow clients or long runs.
