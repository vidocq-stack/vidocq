# Vidocq Runtime — Benchmark log

> Per workspace rule: every performance number cited in code, docs or commit
> messages must have a matching entry here, with the exact command, hardware,
> JVM, raw results, and a delta against the previous run.

---

## BENCH-20270101-01 — 6 h soak on a Clever Cloud task, with the release margins (#272)

- **Date**: 2027-01-01 10:06:10 to 16:06:27 UTC
- **Commit**: `7190d10e15` on `main` (1.0.0-SNAPSHOT)
- **Hardware**: Clever Cloud virtual machine, size XL (8 vCPU, 16 GB); CPU model not recorded; Docker 29.10.2 (amd64)
- **JVM**: the options of `compose.yml`, unchanged (`-Xms256m -Xmx256m`, G1, `AlwaysPreTouch`), 768 MiB for the container.
  **A full GC is forced every 120 s**
- **Load**: 32 users, 50 ms think time, HTTP/1.1, HTTPS and HTTP/2, the driver on the same machine
- **Command**: `soak/clever/task.sh` with `SOAK_DURATION=PT6H SOAK_RELEASE=true`, which runs
  `./run.sh 7190d10e15 PT6H <results>`
- **Results**: **PASSED** with the release margins (RSS +16 MiB, live heap +2 MiB). 19,635,013 requests, 0 errors,
  0 restarts, no error line in the log of the application.

  | Measure (median) | First third | Last third |
  |---|---|---|
  | live heap, B | 10,609,456 | 10,606,944 |
  | RSS, kB | 543,580 | 545,780 |
  | threads | 38 | 38 |
  | descriptors | 56 | 56 |
  | sockets | 37 | 37 |
  | classes | 6868 | 6870 |
  | direct buffers, B | 1,523,712 | 1,540,096 |
  | p99, µs | 2012 | 1988 |

- **Slopes from hour 4, indicators only**: RSS +0.009 MiB/h (upper bound 0.011, under 1.5). Live heap -0.075 MiB/h, but its
  upper bound, 0.194, is above 0.15: two hours of data are too few to bound it. A 12 h run has eight.
- **Delta** with BENCH-20261231-01 (30 min, same machine size, another commit), last thirds: RSS +2.2 %, live heap -0.1 %,
  p99 +20 % (1655 to 1988 µs). Two virtual machines and two durations: the p99 is not evidence of a regression.

## BENCH-20261231-01 — 30 min soak on a Clever Cloud task, the first one there (#272)

- **Date**: 2026-12-31 20:29:31 to 20:59:48 UTC
- **Commit**: `8250b9f13b` on `main` (1.0.0-SNAPSHOT)
- **Hardware**: Clever Cloud virtual machine, size XL (8 vCPU, 16 GB); CPU model not recorded; Docker 29.10.2 (amd64)
- **JVM**: the options of `compose.yml`, unchanged (`-Xms256m -Xmx256m`, G1, `AlwaysPreTouch`), 768 MiB for the container.
  **A full GC is forced every 120 s**
- **Load**: 32 users, 50 ms think time, HTTP/1.1, HTTPS and HTTP/2, the driver on the same machine
- **Command**: `soak/clever/task.sh` with `SOAK_DURATION=PT30M`, which runs `./run.sh 8250b9f13b PT30M <results>`
- **Results**: **PASSED** with the nightly margins (RSS +10 % + 48 MiB, live heap +10 % + 8 MiB). 1,649,928 requests,
  0 errors, 0 restarts, no error line in the log of the application.

  | Measure (median) | First third | Last third |
  |---|---|---|
  | live heap, B | 12,692,384 | 10,620,776 |
  | RSS, kB | 533,544 | 533,940 |
  | threads | 38 | 38 |
  | descriptors | 56 | 56 |
  | sockets | 37 | 37 |
  | classes | 6847 | 6848 |
  | direct buffers, B | 1,490,944 | 1,490,944 |
  | p99, µs | 1482 | 1655 |

- **Delta**: none. The earlier soaks ran on `macuntu`, another machine: this is the first reference of this machine size.

## BENCH-20261228-03 — Foy WebSocket: cost of the CDI request context of each callback (Vidocq/vidocq#65)

Every callback of a WebSocket endpoint now runs in a CDI request context of its own. What does it cost on small messages?

| Item | Value |
|---|---|
| Hardware | Apple M5 Max, macOS; load average 8 at the start, 15 at the end |
| JVM | OpenJDK 25, default options |
| Application | one annotated echo endpoint (`@OnMessage String`), Foy on Chappe with Vauban, on the class path, no bean of the request scope |
| Client | the JDK's `java.net.http.WebSocket`, in the same JVM: 16 connections, each sends 5 bytes when it gets the previous answer |
| Without / with | the same classes; "without" replaces `RequestContexts` by one that only runs the callback |
| Command | a `main` that boots the application, times 2 000 000 calls of `RequestContexts.run` (3 rounds after 3 discarded), then counts the echoes for 4 s, 3 times, after 5 s of warm-up; each variant run twice, in turn |

| | Context alone, ns per call | Echoes per second |
|---|---|---|
| Without | 1, 3, 1, 1, 3, 1 | 106980, 102369, 97757, 114683, 114178, 105303 |
| With | 111, 115, 116, 87, 84, 80 | 99005, 102044, 115838, 107185, 103237, 106140 |

**Reading**: about 0.1 µs for each callback. The throughput shows no difference (medians 106 142 without, 104 689 with,
for a spread of 17 %). No setting is needed to turn the context off. Client and server share the JVM, so the echoes per
second are no capacity figure. No previous run.

## BENCH-20261228-02 — Vaadin on Foy: startup with the scan of the WebSocket endpoints (Vidocq/vidocq#65)

`foy-websocket` now asks for the classes of the application by `@HandlesTypes` (`ServerEndpoint`, `Endpoint`,
`ServerApplicationConfig`). Does it slow the start of a Vaadin application, which brings many jars?

| Item | Value |
|---|---|
| Hardware | Apple M5 Max, macOS; the machine was busy with other builds (load average 51 at the start, 27 at the end) |
| JVM | OpenJDK 25 |
| Application | `vaadin-on-vidocq-example` of `vidocq_vcu_extension_vaadin` `2d26762`, its `vidocq:package` distribution, production mode |
| Before / after | the same distribution; only `foy-api`, `foy-core`, `foy-chappe` and `foy-websocket` differ: built from `26d73e5997`, then with the scan |
| Command | `JDK_JAVA_OPTIONS="-Dvaadin.productionMode=true -Dvidocq.chappe.listener.default.port=<free port>" bin/vaadin-on-vidocq.sh`; `GET /` checked (200), then stopped |
| Runs | 30 starts of each, one of each in turn, after 2 discarded pairs; time of the `Started in` line |

| ms | Median | Min | Max |
|---|---|---|---|
| Before | 452 | 403 | 1722 |
| After | 440 | 399 | 3032 |

Raw, before: 468, 468, 556, 466, 460, 428, 443, 437, 514, 404, 477, 444, 1722, 1075, 583, 699, 911, 620, 409, 442, 462, 498, 411, 444, 414, 433, 405, 444, 403, 424.

Raw, after: 528, 453, 518, 432, 449, 423, 453, 428, 556, 410, 431, 430, 3032, 723, 550, 461, 517, 458, 505, 412, 411, 525, 420, 509, 415, 429, 407, 406, 399, 405.

**Reading**: no difference this measure can show; the 12 ms are within the noise of a loaded machine. To repeat on an
idle one before quoting a figure. No previous run to compare with: the entry of 2026-10-15 measures another application.

## BENCH-20261228-01 — 12 h release soak of the assembled runtime (#272)

- **Date**: 2026-12-27 19:22:28 to 2026-12-28 07:22 CET
- **Commit**: `d0b3d04331` on `main`; image tag `soak-20261227-d0b3d04331-amd64` (`vidocq/soak-app`,
  `vidocq/soak-driver`)
- **JVM**: Temurin 25.0.5.1+2, `-Xms256m -Xmx256m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -XX:+AlwaysPreTouch
  -XX:NativeMemoryTracking=summary`, GC log on. **A full GC is forced every 120 s**
- **Hardware**: Intel Core i7-8700B, 12 threads, 31 GB RAM, governor `powersave`
- **OS**: Linux 5.15.0-191 (amd64), Docker 29.9.2
- **Load**: 32 users, 50 ms think time, HTTP/1.1, HTTPS and HTTP/2, the driver on the same host
- **Command** (beside `compose.yml`, from
  `vidocq-runtime-integration-tests/vidocq-runtime-soak-driver/soak/` of that commit):
  ```bash
  SOAK_RELEASE=true ./run.sh soak-20261227-d0b3d04331-amd64 PT12H results
  ```
- **Results**: **PASSED** with the release margins (RSS +16 MiB, live heap +2 MiB). 38,148,112 requests, 0 errors, no
  `ANOMALY` line in `watch.log`.

  | Measure (median) | First third | Last third |
  |---|---|---|
  | live heap, B | 11,748,488 | 10,710,600 |
  | RSS, kB | 515,984 | 516,408 |
  | threads | 45 | 45 |
  | descriptors | 56 | 56 |
  | sockets | 37 | 37 |
  | classes | 6976 | 6977 |
  | direct buffers, B | 1,507,328 | 1,523,712 |
  | p99, µs | 2854 | 2836 |

  Hourly medians: RSS 510,084 kB at hour 0, 515,984 at hour 2, 516,440 at hour 12 (+6.2 MiB from hour 0).
  Slopes from +4 h (indicators only): RSS +0.028 MiB/h (upper 95 % bound 0.031), live heap -0.073 MiB/h.
  NMT committed total: 437,624 kB at the first hourly probe, 417,803 kB at the end.

- **Delta vs BENCH-20261227-01** (not the same code nor the same JVM options):
  - **p99 is no longer bimodal**: no 10 s sample above 20 ms (27.9 % before); largest p99 18.6 ms, in the first
    sample; the only p999 above 100 ms is that sample too (634 ms). The run holds the fix of Chappe BUG-20261226-92
    (#1450), which the earlier commit did not: consistent with it, not an isolated experiment.
  - RSS starts higher (about 498 MiB against 411) with `AlwaysPreTouch`, and rises less (+6.2 MiB against +13.6).
- **Notes**:
  - **The host was not idle**: CI jobs ran on its runners (pull request builds between 20:24 and 23:06, the TCK
    nightly from 04:00 to 04:17) and the fuzz nightly from 07:00 to the end. Largest 10 s p99 in the job windows 7.8
    to 13.0 ms, against 4.9 ms outside them after the warm-up. The harness's verdict on the samples up to 07:00 is
    **PASSED** too.
  - Raw series (`samples.csv`, `verdict.txt`, `run.txt`, `app.log`, hourly NMT) are kept with the run.

## BENCH-20261227-01 — 24 h soak of the assembled runtime (#272)

- **Date**: 2026-12-26 13:07:39 to 2026-12-27 13:07:58 CET
- **Commit**: `eb9dcc1931`, on the branch of #1444 before its rebase (`9e70e7ad59` on `main`); image tag
  `soak-20261226-eb9dcc1931-amd64` (`vidocq/soak-app`, `vidocq/soak-driver`)
- **JVM**: Temurin 25.0.5.1+2, `-Xms256m -Xmx256m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`; no `AlwaysPreTouch`,
  no NMT, no GC log. **A full GC is forced every 120 s**: the run measures the memory retained, not the natural
  behaviour of the collector
- **Hardware**: Intel Core i7-8700B, 12 threads, 31 GB RAM
- **OS**: Linux 5.15.0-191 (amd64), Docker 29.9.2; application container limited to 768 MiB, no CPU limit
- **Load**: 32 users, 50 ms think time, HTTP/1.1, HTTPS and HTTP/2, the driver on the same host
- **Command** (beside `compose.yml`, from
  `vidocq-runtime-integration-tests/vidocq-runtime-soak-driver/soak/` of that commit):
  ```bash
  ./run.sh soak-20261226-eb9dcc1931-amd64 PT24H results
  ```
- **Results**: **PASSED**. 77,771,291 requests (about 900 /s), 0 errors, 0 failed samples; application not
  OOM-killed, 0 restarts, 0 error lines in its log.

  | Measure (median) | First third | Last third | Limit |
  |---|---|---|---|
  | live heap, B | 10,721,120 | 10,732,496 | 19.2 MiB |
  | RSS, kB | 428,440 | 434,720 | 515,090 (503 MiB) |
  | threads | 44 | 44 | 56 |
  | descriptors | 54 | 54 | 75 |
  | sockets | 36 | 36 | 55 |
  | classes | 6933 | 6933 | 7270 |
  | direct buffers, B | 1,523,712 | 1,523,712 | 9.6 MiB |
  | p99, µs | 3586 | 3507 | 12.2 ms |

  After the drain: 22 descriptors, 4 sockets, no borrowed connection, no waiting borrower.

  Hourly medians, hours 0 to 23:

  | Hours | RSS, MiB | Live heap, MiB |
  |---|---|---|
  | 0 / 1 / 2 / 3 | 410.9 / 414.6 / 417.5 / 417.6 | 10.24 / 10.24 / 10.21 / 10.23 |
  | 4 to 8 | 418.4 | 10.22 to 10.23 |
  | 9 to 12 | 418.7 | 10.22 to 10.23 |
  | 13 to 23 | 424.5 | 10.23 to 10.24 |

  Slopes from +15 min (least squares on 10-minute means, 95 % CI):

  | Measure | Slope per hour |
  |---|---|
  | live heap | -0.005 MiB [-0.009; -0.000] |
  | old generation after GC | 0.000 MiB [-0.000; +0.001] |
  | RSS | +0.490 MiB [+0.453; +0.528] |
  | RSS, last 4 h | +0.028 MiB [+0.008; +0.047] |
  | classes | +0.03 [+0.02; +0.04] |
  | threads, descriptors, sockets, direct buffers | 0 |
  | p99 | -0.04 ms [-0.13; +0.05] |

- **Delta vs the previous run**: first run.
- **Notes**:
  - **Slow RSS rise of the first hours** (+7.5 MiB): G1 touching free pages of the fixed 256 MiB committed heap
    (memory mappings read without attaching: Java heap +0.9 MiB resident between +3 h and +10 h).
  - **Two native steps**, at 01:52:09 and 02:09:19 CET, +5.7 MiB together, in one glibc malloc arena, unchanged
    until the end, with no other measure moving. **Attribution unknown**: no NMT in this run.
  - **p99 is bimodal**: 27.9 % of the 10 s samples are above 20 ms (22 to 33 % every hour), median of those
    50.2 ms (5th to 95th percentile 49.9 to 50.3); the others are a few ms. p999 is 50.3 to 50.8 ms in every sample
    but the first (605.6 ms). No alignment with the forced GC. Hypothesis, not proven: the run's commit predates
    the fix of Chappe BUG-20261226-92 (#1450); to be confirmed by a later run.
  - **Monitoring gap** from 02:40 to 09:23 CET (the watching machine slept); the sampler runs on the benchmark
    host and `samples.csv` has no hole.
  - **What the rule can see at 24 h**: comparing the thirds, it tolerates up to about 5.7 MiB/h of RSS and
    0.57 MiB/h of live heap (about 4.6 and 0.46 with its check of the last samples). PASSED does not exclude a
    slower drift.
  - Raw series (`samples.csv`, `verdict.txt`, `run.txt`, `app.log`) are kept with the run.

## 2026-12-17 — Start-up once Ravel is the only configuration engine (#925, after)

The same four applications as the entry below, built again on the branch of #925, where `vidocq-runtime-core` brings
Ravel: the application created with `webserver-chappe` alone now has MicroProfile Config. The distributions of the
entry below (*before*, `main` at `63fb09e4f`) were started again in the same run, in turn with the new ones, so that
both see the same machine.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | AMD Ryzen 7 5800H, 8 cores / 16 threads, 28 GB RAM, Linux 6.8.0-138; the machine also hosts the CI runner (load average 6.2 at the start of the runs, 2.8 at the end) |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`), default flags |
| Code     | *before*: `main` at `63fb09e4f`; *after*: branch `refactor/config-ravel-only` at `73e9cf8fd` plus its working tree (the commit that carries this entry), 0.6.0-SNAPSHOT, built into a scratch local repository |
| Apps     | as below: `vidocq:create -Dname=benchapp -DgroupId=com.example -Dextensions=webserver-chappe` (*Chappe*) and `-Dextensions=webserver-chappe,config-ravel` (*Chappe + config-ravel*); the *one bean* variants add one `@ApplicationScoped` class |
| Build    | `./mvnw -o -DskipTests package`. After, the four applications report `cdi extensions  1 extension frozen at build`: Ravel's, without `config-ravel` too |
| Start    | `JAVA_OPTS="-Dvidocq.http.port=0" target/benchapp-1.0.0-SNAPSHOT/bin/benchapp.sh`, stopped once it logs `Started in` |
| AOT      | one training start with `JAVA_OPTS="-XX:AOTCacheOutput=<app>.aot -Dvidocq.http.port=0"`, stopped after 4 s; then starts with `-XX:AOTCache=<app>.aot`. The caches of the *before* distributions are those of the entry below |
| Runs     | 15 starts per shape, the eight distributions started in turn |

### Results

Medians of 15 starts of `Started in`, minimum and maximum in brackets; `process` is the JVM uptime printed beside it.

| Application | cold, before | cold, after | AOT cache, before | AOT cache, after |
|-------------|--------------|-------------|-------------------|------------------|
| Chappe (the default application) | 173.9 ms (167.7 to 179.0) | 242.3 ms (233.8 to 281.1) | 47.7 ms (46.4 to 56.5) | 86.4 ms (82.3 to 100.9) |
| Chappe + config-ravel | 247.2 ms (237.4 to 297.1) | 239.6 ms (235.5 to 289.8) | 83.5 ms (81.4 to 97.7) | 84.8 ms (82.5 to 96.2) |
| Chappe, one bean | 202.5 ms (198.1 to 218.2) | 249.6 ms (240.1 to 286.7) | 66.0 ms (62.3 to 75.4) | 93.6 ms (87.5 to 112.3) |
| Chappe + config-ravel, one bean | 254.2 ms (245.7 to 651.1) | 249.7 ms (241.9 to 294.0) | 94.8 ms (89.3 to 104.5) | 91.9 ms (88.7 to 98.4) |

| Application | cold process, before | cold process, after | AOT cache process, before | AOT cache process, after |
|-------------|----------------------|---------------------|---------------------------|--------------------------|
| Chappe (the default application) | 298 ms | 369 ms | 103 ms | 146 ms |
| Chappe + config-ravel | 382 ms | 368 ms | 143 ms | 143 ms |
| Chappe, one bean | 331 ms | 379 ms | 123 ms | 155 ms |
| Chappe + config-ravel, one bean | 386 ms | 379 ms | 156 ms | 154 ms |

Phases of one cold start of each new distribution (`-Dvidocq.startup.report=detailed`): configure 64 to 73 ms, scan 10
to 15 ms, build 112 to 118 ms, extensions 27 to 28 ms. With and without `config-ravel` they are the same application
now.

### Raw results (`Started in` ms / process ms, in run order)

```
cold before Chappe                           178.431/305 179.027/307 173.675/300 177.872/302 170.166/299 172.474/297 167.721/291 175.004/297 173.850/298 167.853/290 169.951/295 174.883/297 169.030/294 177.561/314 176.688/301
cold before Chappe + config-ravel            257.706/388 247.171/379 248.465/455 239.220/367 245.986/377 254.383/387 239.130/364 238.844/363 256.354/392 237.354/361 246.841/373 250.799/383 241.442/382 297.087/434 251.861/383
cold before Chappe, one bean                 208.614/336 211.929/337 198.664/324 198.094/323 200.286/327 199.078/324 199.172/327 202.436/331 204.755/333 213.427/337 198.839/323 214.137/345 202.466/331 218.248/362 205.033/336
cold before Chappe + config-ravel, one bean  250.835/384 262.543/405 245.684/375 261.916/399 248.894/384 254.170/384 253.736/389 248.912/380 249.572/378 255.180/386 253.095/381 287.266/443 309.576/478 256.642/396 651.056/785
cold after  Chappe                           236.112/369 257.971/406 238.768/362 243.261/367 244.277/371 240.901/365 238.175/362 241.566/370 233.759/358 236.246/363 255.305/384 273.686/414 281.097/422 249.905/386 242.317/369
cold after  Chappe + config-ravel            237.035/371 248.148/386 243.575/368 258.052/382 238.891/366 238.178/362 235.516/360 236.642/362 239.274/364 239.221/364 239.607/363 289.758/439 286.530/439 245.307/376 250.793/385
cold after  Chappe, one bean                 258.496/396 244.942/374 259.783/393 242.070/371 244.086/375 257.263/392 249.589/378 249.128/379 243.656/378 240.094/367 250.299/379 274.340/422 286.678/427 245.534/399 258.374/395
cold after  Chappe + config-ravel, one bean  248.401/376 247.623/378 241.865/368 252.073/379 245.046/374 243.830/372 260.338/390 249.706/385 246.154/374 265.862/401 251.681/379 262.924/391 294.031/446 244.963/378 289.839/425
aot  before Chappe                           54.730/113 56.487/123 46.877/101 47.302/103 46.645/100 47.331/102 47.909/104 46.853/102 46.354/102 46.651/105 53.364/108 50.166/108 47.771/103 48.105/103 47.710/102
aot  before Chappe + config-ravel            97.668/163 84.699/144 82.808/146 81.828/140 81.390/141 83.146/142 87.054/148 83.951/143 83.504/143 86.003/145 83.626/143 83.102/142 82.177/141 88.309/151 82.430/142
aot  before Chappe, one bean                 75.418/143 67.670/125 70.564/131 65.284/124 65.968/123 71.594/135 63.623/121 63.482/121 63.172/123 67.053/125 70.511/131 66.208/123 62.301/120 64.112/122 65.470/122
aot  before Chappe + config-ravel, one bean  93.268/163 104.497/167 95.610/158 90.801/151 97.395/161 89.276/150 96.409/156 92.297/152 93.188/153 101.602/164 92.969/154 94.939/155 97.339/158 94.754/155 93.805/163
aot  after  Chappe                           100.947/169 89.671/149 85.247/145 94.186/155 87.853/147 82.668/142 88.291/146 86.129/144 89.785/151 85.315/144 86.605/144 82.258/141 82.601/141 86.448/148 85.847/147
aot  after  Chappe + config-ravel            96.169/154 89.751/152 85.893/143 84.801/143 83.715/143 83.529/141 87.926/147 83.676/144 94.794/157 85.529/149 83.050/141 84.718/143 83.697/142 86.432/145 82.519/142
aot  after  Chappe, one bean                 112.265/184 93.516/153 97.896/161 99.158/160 88.899/152 90.307/151 94.378/163 93.601/166 96.568/158 88.985/148 94.352/155 88.107/148 94.062/156 89.811/152 87.468/147
aot  after  Chappe + config-ravel, one bean  91.859/154 96.936/159 96.076/159 91.451/151 90.462/152 96.166/157 98.353/162 89.265/151 91.618/152 91.388/151 96.895/159 97.665/162 88.740/149 90.922/152 95.492/155
```

### Delta vs previous run

Against the *before* of the same run:

- the default application, which had no MicroProfile Config: +68.5 ms cold (+39 %), +38.7 ms with an AOT cache (+81 %);
  with one bean, +47.1 ms (+23 %) and +27.6 ms (+42 %). It starts as an application with `config-ravel` did: that is
  the cost the entry below measured, and the maintainer accepted it on 2026-12-17;
- an application that declared `config-ravel`: -7.6 ms cold and +1.3 ms with an AOT cache without a bean, -4.5 ms and
  -2.9 ms with one, all within the spread of the runs. Removing the native engine neither costs nor gains start-up
  time.

The *before* medians of this run are within 6 ms of those of the entry below (176.0, 250.9, 207.7 and 255.1 ms cold;
47.4, 85.5, 64.1 and 91.9 ms with an AOT cache).

---

## 2026-12-17 — Start-up of an application with the Chappe extension, with and without Ravel (#925, step 1)

The measurement #925 asks for before the runtime takes Ravel as its only configuration engine: what an application
that has no MicroProfile Config today would pay. Measured on `main` as it is, where `config-ravel` is still opt-in.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | AMD Ryzen 7 5800H, 8 cores / 16 threads, 28 GB RAM, Linux 6.8.0-138; the machine also hosts the CI runner (load average 2.3 to 3.2 during the runs) |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`), default flags |
| Code     | `main` at `63fb09e4f`, 0.6.0-SNAPSHOT, built into a scratch local repository |
| Apps     | `vidocq:create -Dname=benchapp -DgroupId=com.example -Dextensions=webserver-chappe` (*Chappe*) and `-Dextensions=webserver-chappe,config-ravel` (*Chappe + Ravel*): no class, `vidocq.properties` as created. The *one bean* variants add one `@ApplicationScoped` class with one method to each |
| Build    | `./mvnw -o -DskipTests package`: the `vidocq:package` distribution, the CDI extensions frozen at build (`cdi extensions  1 extension frozen at build` with Ravel) |
| Start    | `JAVA_OPTS="-Dvidocq.http.port=0" target/benchapp-1.0.0-SNAPSHOT/bin/benchapp.sh`, stopped once it logs `Started in` |
| AOT      | one training start with `JAVA_OPTS="-XX:AOTCacheOutput=<app>.aot -Dvidocq.http.port=0"`, stopped after 4 s; then starts with `-XX:AOTCache=<app>.aot` |
| Runs     | 15 starts per shape, the four applications started in turn so that the load of the machine falls on all of them alike |

### Results

`Started in` is the runtime's own line (bootstrap to ready); `process` is the JVM uptime it prints beside it. Medians
of 15 starts, minimum and maximum in brackets.

| Application | cold `Started in` | cold process | AOT cache `Started in` | AOT cache process |
|-------------|-------------------|--------------|------------------------|-------------------|
| Chappe | 176.0 ms (167.5 to 210.5) | 305 ms (289 to 352) | 47.4 ms (45.7 to 51.4) | 102 ms (100 to 109) |
| Chappe + Ravel | 250.9 ms (237.0 to 315.4) | 385 ms (363 to 464) | 85.5 ms (80.8 to 99.3) | 147 ms (138 to 160) |
| Chappe, one bean | 207.7 ms (196.0 to 265.4) | 336 ms (324 to 414) | 64.1 ms (62.9 to 70.6) | 122 ms (120 to 131) |
| Chappe + Ravel, one bean | 255.1 ms (241.9 to 285.3) | 392 ms (368 to 988) | 91.9 ms (90.0 to 99.4) | 152 ms (149 to 163) |

What Ravel adds:

| Application | cold `Started in` | cold process | AOT cache `Started in` | AOT cache process |
|-------------|-------------------|--------------|------------------------|-------------------|
| no bean  | +74.9 ms (+43 %) | +80 ms (+26 %) | +38.1 ms (+80 %) | +45 ms (+44 %) |
| one bean | +47.4 ms (+23 %) | +56 ms (+17 %) | +27.8 ms (+43 %) | +30 ms (+25 %) |

Where it goes, from one start of each with `-Dvidocq.startup.report=detailed` (cold):

| Application | configure | scan | build | extensions |
|-------------|-----------|------|-------|------------|
| Chappe | 54 ms | 9 ms | 48 ms | 33 ms |
| Chappe + Ravel | 70 ms | 10 ms | 110 ms | 27 ms |
| Chappe, one bean | 56 ms | 10 ms | 82 ms | 31 ms |
| Chappe + Ravel, one bean | 66 ms | 14 ms | 110 ms | 28 ms |

- `configure`, where the configuration is built and first read: +10 to +16 ms. That is the engine itself
  (`ravel-core`, the MicroProfile Config API, the five sources of the extension).
- `build`, the container: +62 ms without a bean, +28 ms with one. Ravel's CDI side (`ravel-cdi-vauban`) brings the
  first bean of an application that has none (`RavelConfigProducer`), so that application pays there the bean
  machinery of Vauban that any bean costs (34 ms: 48 ms to 82 ms), and in both the check of the frozen extension
  record and Ravel's own classes.
- Classes loaded (`-Xlog:class+load`): 2502 without Ravel and 2856 with it, no bean; 2671 and 2868 with one bean,
  68 of them Ravel's and the MicroProfile Config API's.

### Raw results (`Started in` ms / process ms, in run order)

```
cold  Chappe                   168.181/293 167.492/289 174.020/300 169.186/293 180.653/313 180.530/305 207.920/339 210.483/352 183.569/320 173.138/300 175.172/298 175.999/319 170.524/294 188.659/330 182.874/312
cold  Chappe + Ravel           244.292/370 250.886/375 245.591/372 236.967/363 246.800/385 315.351/449 308.956/464 286.555/427 266.100/401 244.943/374 250.436/378 269.788/410 257.277/386 259.821/389 237.347/363
cold  Chappe, one bean         204.446/334 207.698/333 200.401/328 196.017/327 208.444/336 265.440/406 254.330/414 239.962/392 217.785/345 202.595/334 197.663/363 212.746/350 216.016/350 203.345/332 200.212/324
cold  Chappe + Ravel, one bean 253.797/380 265.043/400 255.106/392 244.351/372 241.934/368 281.565/428 277.371/418 271.300/417 254.027/402 256.157/988 256.714/389 253.217/385 285.254/427 243.664/371 244.412/375
aot   Chappe                   48.500/103 47.260/101 50.748/107 45.921/101 46.298/100 45.655/103 51.431/108 47.010/102 47.734/102 50.351/109 46.176/100 47.770/102 47.128/101 47.414/102 49.270/107
aot   Chappe + Ravel           85.628/147 83.399/142 91.866/158 89.242/150 88.502/148 99.309/160 82.981/144 85.688/149 91.733/151 83.434/142 80.795/138 81.407/140 85.465/148 84.765/143 82.453/140
aot   Chappe, one bean         63.519/122 64.378/125 66.117/123 65.310/127 62.945/120 68.501/131 63.482/120 64.075/122 63.344/121 64.904/122 70.625/131 63.198/120 62.989/120 63.690/120 64.800/122
aot   Chappe + Ravel, one bean 92.452/154 91.075/150 90.298/150 99.359/163 92.895/152 91.789/152 91.468/150 90.559/151 93.122/154 91.931/151 91.085/152 95.379/157 96.847/157 89.972/149 94.081/154
```

### Delta vs previous run

No previous entry for this shape. The 2026-10-25 entry (REST + Health, another machine) is not comparable.

### Decision input for #925

Step 1 of #925 says to speed up Ravel's start before going on when the gap is too large. On the application the
issue names, the gap is +43 % cold and +80 % with an AOT cache. The work stopped here, before step 2, for the
maintainer to decide. He accepted the cost the same day; the entry above measures the result.

---

## 2026-11-18 — `vidocq:dev` on macOS: from a save to the recompile, the JDK's watcher against the file times read every 200 ms (#651)

- **Hardware/JVM**: Apple M5 Max (18 cores, 128 GB), macOS 27.2 (Darwin 27.2.0 arm64), Temurin 25+36, Maven 3.10.0, private local repository, offline. Other sessions ran builds on the machine at the same time.
- **Code**: branch `feat/dev-source-poll`, commit `1eb5c873` (on `main` 2590d21d). *Before* = `-Dvidocq.dev.watchPollMillis=0`, which keeps the JDK's `sun.nio.fs.PollingWatchService` (the code path of `main`); *after* = the default, 200 ms.
- **Project**: `vidocq-runtime-cassini-rest-example`, in the reactor; the edit changes a string literal in the method body of `StatsService.report()` (a hot swap), ten saves, each 2 to 4 s after the previous reload (random phase).
- **Command**: `./mvnw -ntp -o -pl vidocq-runtime-examples/vidocq-runtime-cassini-rest-example io.vidocq.runtime:vidocq-runtime-maven-plugin:dev -Dvidocq.dev.watchPollMillis=<0|200> -Dvidocq.dev.debug=false -Dvidocq.dev.continuousTesting=false -Dvidocq.dev.systemProperties=vidocq.chappe.listener.default.port=18080`, driven by a throwaway Python script (not committed) that writes the file and stamps each output line as it reads it. *Detected* = from the write to the line `Changes detected — recompiling`, so it includes the 250 ms debounce; *signalled* = from the write to the line `Hot reload signalled after … ms`.

| Mode | Detected, ms (10 saves) | Median | Signalled, ms (10 saves) | Median |
|---|---|---|---|---|
| before (JDK watcher) | 870 1090 963 1021 893 1016 666 805 922 428 | 908 | 3445 3495 3285 3253 3356 3084 2686 2783 2928 2491 | 3169 |
| after (200 ms) | 340 419 376 358 314 446 334 284 263 421 | 349 | 2382 2843 2838 2831 2731 2720 2930 2761 2932 3080 | 2835 |

### Delta vs previous run

First measurement of this latency. Detected: median −559 ms (−62 %), worst −644 ms; signalled: median −334 ms (−11 %), the recompile (a whole Maven run) varies more than the saving. The before samples span 428 to 1090 ms only, not the 215 to 1902 ms of the ticket's probe: the phases of the ten saves did not cover the 2 s polling period; the after samples, 263 to 446 ms, are the debounce plus at most one 200 ms interval.

- **Hardware/JVM**: Apple M5 Max (18 cores, 128 GB), macOS 27.2, Temurin 25+36, Maven 3.10.0, local repository warm, offline. Other sessions built on the machine during the runs (load average 5 to 6).
- **Projects**: three examples of the reactor, copied out of it, listener on port 0: `vidocq-runtime-cassini-rest-example` (18 classes in `target/classes`), `vidocq-runtime-petstore-example` (51), `vidocq-runtime-foy-servlet-example` (71, the Bistro).
- **Command**: `mvn -o -ntp -B -q process-classes` once, then each start is `mvn -o -ntp -B vidocq:dev -Dvidocq.dev.debug=false -Dvidocq.devconsole.port=0 -Dvidocq.dev.continuousTesting=false`, stopped once the application has started. *Pass* = the time in the DEBUG line of `io.vidocq.runtime.core.VidocqDevReloadLoop` (`Application layer: 71 classes of the application's directories loaded ahead of their first use (15 ms)`), three starts with `-Dvidocq.dev.jvmArgs=-Djava.util.logging.config.file=<a file that sets that logger to FINE>`. *Uptime* = the `process running for … ms` of the runtime's `Started in` line, five starts with the preload and five with `-Dvidocq.dev.preloadClasses=false`, default logging.

| Example | Classes | Pass (ms) | Uptime at the start, preload on (ms) | Uptime at the start, preload off (ms) |
|---|---|---|---|---|
| cassini-rest | 18 | 8 / 8 / 8 | 280 / 267 / 271 / 270 / 273 | 264 / 267 / 266 / 277 / 270 |
| petstore | 51 | 13 / 12 / 12 | 402 / 396 / 414 / 399 / 418 | 399 / 397 / 387 / 398 / 396 |
| foy-servlet (Bistro) | 71 | 15 / 15 / 15 | 329 / 312 / 314 / 309 / 314 | 334 / 309 / 317 / 311 / 308 |

- **Delta**: no previous entry for this pass. It takes 8 to 15 ms for 18 to 71 classes. The mean uptime at the start moves by 0 to 10 ms (cassini-rest 272 vs 269, petstore 406 vs 395, Bistro 316 vs 316), inside the spread of the runs: most of these classes are loaded during the start anyway, so the pass loads them earlier more than it loads more. `Started in`, which is counted after the pass, reads lower with the preload (Bistro 192 to 200 ms vs 206 to 217 ms).

## 2026-11-01 — JSON-B: generated bindings vs the reflective mapping, on a plain-POJO REST endpoint

- **Hardware/JVM**: Apple M5 Max (18 cores, 128 GB), macOS, Temurin 25+36, Maven 3.9.16, local repository warm.
- **Project**: `vidocq create --name pj -x cassini-rest`; `com.example.pj.catalog.Product extends com.example.pj.common.BaseEntity` (non-final, getters/setters: `id`, `createdAt` `LocalDateTime`, `name`, `price` `BigDecimal`, `tags` `List<String>`, `available`); `GET /products` returns 50 of them (≈ 6.3 KB of JSON). Champollion with champollion#66 (bindings for non-final classes and hierarchies).
- **Variants**: *generated* — as built, `Product$$Binding` listed, no `opens`; *reflective* — `opens` for both packages added, the `JsonbBinding` services file emptied, so the same build maps `Product` by reflection.
- **Command**: `mvn -o vidocq:run`; startup = the runtime's `Started in … ms`; first request = one `GET /products` timed from a client right after start; throughput = `ab -k -c 32 -n 30000 http://localhost:8080/products` after `-n 5000` of warm-up; 3 starts per variant (`perf/bench-json.sh`).

| Variant | Startup (ms) | First `GET` (ms) | Throughput (req/s) |
|---|---|---|---|
| generated | 103.4 / 99.2 / 100.7 | 45.5 / 45.4 / 47.2 | 85 535 / 85 891 / 86 051 |
| reflective | 99.3 / 101.9 / 101.8 | 50.0 / 48.1 / 46.7 | 82 220 / 82 894 / 84 997 |

- **Delta**: no previous entry. Startup is the same (bindings are instantiated at first use); the first request is ≈ 2 ms faster (no introspection of `Product`); steady throughput ≈ +3 % (85.8 k vs 83.4 k req/s median) — the runtime's reflective mapping was already cached `MethodHandle`s, so the gain is small on the hot path. The real gain is structural: no `opens`, no reflection, AOT-friendly.

## 2026-11-01 — `vidocq:generate` on every build (BUG-20261101-03)

- **Hardware/JVM**: Apple M5 Max, macOS, Temurin 25, Maven 3.9.16, local repository warm, offline-equivalent (all artifacts resolved).
- **Projects**: `plain` = `vidocq create -x cassini-rest` (no dependency a brick selects); `reader2` = `vidocq create -x cassini-rest -x mansart-data -x flyway-migration` + `bookshelf-lib` (one `@Repository`, compiled without processor).
- **Command**: `mvn -ntp clean package -DskipTests` and `mvn -ntp package -DskipTests` (no change), each with the goal (now the default) and with `-Dvidocq.generate.skip=true` (the build before this change), alternated, 3 runs; wall time.

| Project | Run | With `generate` (s) | Skipped (s) |
|---|---|---|---|
| plain | clean package | 1.83 / 1.81 / 1.82 | 1.78 / 1.77 / 1.84 |
| plain | package, no change | 1.38 / 1.38 / 1.47 | 1.34 / 1.41 / 1.31 |
| reader2 | clean package, processor cache warm | 1.96 / 2.08 / 2.33 | 2.02 / 1.94 / 2.19 |
| reader2 | package, no change | 1.57 / 1.60 / 1.65 | — |
| reader2 | clean package, empty `cacheDir` | 2.51 | — |

- **Delta**: no previous entry for this goal. An application with no selected dependency pays ≈ 0.04 s (within noise); a library jar costs ≈ 0.4 s on a cold processor cache, then ≈ 0.1 s.

## 2026-10-25 — A created application: `vidocq start` and its `vidocq:jlink` image

Startup of the application of the 0.4.0 getting started (Vidocq/vidocq#339): `vidocq create --name todo -g com.example
-x cassini-rest`, then `vidocq extension add knock-health`, nothing else edited. Quoted in the "Developer Joy in Vidocq
0.4.0" blog post, to be measured again on 0.4.0-RC1.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | Apple M5 Max, 18 cores, 128 GB RAM, macOS 27.0 |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`); the jlink image embeds the same JDK, stripped |
| Maven    | 3.9.16 via the `./mvnw` that `vidocq create` writes |
| Code     | 0.4.0-SNAPSHOT of #352 + #356 + #361 together (local scratch build `2b85e3c0`), CLI from that build's zip |
| App      | REST (`HelloResource`) + Health, `vidocq.http.port=8080`, default profile (prod) |
| start    | `vidocq start` (runs `vidocq:run`: forked lifecycle up to `process-classes`, then the application) |
| jlink    | `vidocq build jlink`, then the image's `bin/java -m io.vidocq.runtime.core/io.vidocq.runtime.core.Vidocq` (what `bin/todo` runs, without its `sh` wrapper) |
| Run      | one start per run, `GET /hello` checked (200) after `Started in`, then stopped |

### Results

`Started in` is the runtime's own line (bootstrap to ready); `process` is the JVM uptime it prints beside it.

| Run | start `Started in` | start process | jlink `Started in` | jlink process |
|-----|--------------------|---------------|--------------------|---------------|
| 1   | 121.2 ms | 212 ms | 120.9 ms | 223 ms |
| 2   | 111.1 ms | 196 ms | 119.7 ms | 232 ms |
| 3   | 109.7 ms | 195 ms | 119.2 ms | 231 ms |
| 4   | 111.6 ms | 197 ms | 119.3 ms | 232 ms |
| 5   | —        | —      | 118.5 ms | 221 ms |
| 6   | —        | —      | 118.1 ms | 227 ms |
| **median of runs 2+** | **111.1 ms** | **196 ms** | **119.2 ms** | **231 ms** |

Size: the jlink image is 40 MB with its JDK; `vidocq build jlink` took 5 s on a warm local repository.

Run 1 of each shape follows a build and is excluded from the median. An earlier run of the same image, right after
its build, printed 121.7 ms for a process of 1424 ms: the first start of a fresh image pays its cold file cache.

Delta: no previous entry for this shape. The audit figures quoted while drafting the post (130 ms for `vidocq start`,
133 ms for the image) were not recorded here; this entry replaces them.

---

## 2026-10-15 — Vaadin 25 on Foy: startup of a `vidocq:package` distribution and of a `vidocq:jlink` image

Startup of the Vaadin 25 spike (one `@Route` view, `vaadin-core` + `vaadin-prod-bundle`, production mode), quoted
in the Vaadin guide of the docs and in the blog post. It is the first time a Vaadin application links with `vidocq:jlink`.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | Apple M5 Max, 18 cores, 128 GB RAM, macOS 27.0.1 |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`); the jlink image embeds the same JDK, stripped |
| Maven    | 3.9.16 via `./mvnw`, isolated local repository |
| Code     | vidocq `9cb111ef` (origin/main), Vauban `61e7e404` (vauban#168), Foy `c8d5f724` (origin/main, with foy#50), Vaadin BOM 25.3.2 (`flow-*` 25.3.3) |
| App      | `vidocq.app.layer=all`; `vauban:modularize` in `all-automatic` mode over the whole closure (62 jars patched) |
| Package  | `./mvnw -o clean package vidocq:package -Dvidocq.app.layer=all -Dvaadin.productionMode=true`, then `bin/spike-vaadin.sh` |
| jlink    | `./mvnw -o clean package vidocq:jlink -Dvaadin.productionMode=true -Dvidocq.jlink.mergeSharedResources=true -Dvauban.modularize.forceExplicit=true`, then `target/dist/bin/spike-vaadin` |
| Run      | `JDK_JAVA_OPTIONS=-Dvaadin.productionMode=true`; one start per run, `GET /` checked (200) after `Started in`, then stopped |

### Results

`Started in` is the runtime's own line (bootstrap to ready); `process` is the JVM uptime it prints beside it.

| Run | package `Started in` | package process | jlink `Started in` | jlink process |
|-----|----------------------|-----------------|--------------------|---------------|
| 1   | 307.1 ms | 454 ms | 335.3 ms | 500 ms |
| 2   | 306.6 ms | 454 ms | 331.2 ms | 510 ms |
| 3   | 308.1 ms | 462 ms | 329.9 ms | 506 ms |
| 4   | 309.4 ms | 465 ms | 333.1 ms | 505 ms |
| 5   | 310.0 ms | 461 ms | 333.6 ms | 509 ms |
| **median** | **308.1 ms** | **461 ms** | **333.1 ms** | **506 ms** |

Size: the distribution is 19 MB without a JDK (69 jars in `app/`), the jlink image 68 MB with its JDK.

The first start of a freshly built jlink image took 537 ms (`Started in`); it is excluded, as the five above follow
it. The image starts about 25 ms slower than the distribution, most likely from reading compressed resources out of
the `jimage` (`vidocq.compress` defaults to `zip-6`); not investigated further.

Delta: no previous run of these two shapes.

---

## 2026-10-14 — `vidocq:dev` in-JVM reload under `vidocq.app.layer=all` (application layer with its libraries)

This entry sets spec criterion 3 of the application-layer design (Vidocq/vidocq#247). It times the in-JVM hot reload (application-layer re-creation, the default since M2) for three cases:
the Foy Servlet example under `classes` and under `all`, and a Vaadin 25 on Foy spike under `all`
(69 archives). The child-side phases were timed with throwaway timers that were reverted afterwards (see the
measurement report).

### Setup

| Field    | Value |
|----------|-------|
| Hardware | Apple M5 Max, 18 cores, 128 GB RAM, macOS 27.0.1 (Darwin 27.0.0) |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`) |
| Maven    | 3.9.16 via `./mvnw`, isolated local repository (`MAVEN_ARGS=-Dmaven.repo.local=<scratch>/m2-applayer`) |
| Code     | vidocq `926f9a28` (origin/main, with vidocq#249), Vauban `172d0e5c` (origin/main) |
| Command  | `cd vidocq-runtime-examples/vidocq-runtime-foy-servlet-example && ../../mvnw -B -ntp -o vidocq:dev -Dvidocq.dev.debug=false -Dvidocq.dev.continuousTesting=false -Dvidocq.app.layer=<classes\|all>`; Vaadin spike: `./mvnw -B -ntp -o vidocq:dev -Dvidocq.dev.debug=false -Dvidocq.dev.continuousTesting=false -Dvidocq.app.layer=all -Dvidocq.dev.jvmArgs=-Dvaadin.productionMode=true` |
| Edit     | `echo "// rm-reload N" >> MenuServlet.java` (Vaadin: `MainView.java`), then wait for the child's `target/.vidocq-dev-reload.ready` |

### Results

There were 6 reloads per configuration, and the first is excluded as warm-up. Edit → ready is measured
externally, from the append to the `.ready` write. The host line `Hot reload signalled after <X> ms (in-JVM layer
swap)` covers the recompile only: `Reloaded in` is printed only by the respawn path. The child-side figure
covers `bootstrap.shutdown()` + `resetForReload` + `installIfConfigured` + `configure` + `start`.

Raw (reloads 2–6):

```
servlet classes  edit->ready ms: 3888 3872 3907 4254 3680   child ms: 26.7 24.8 20.2 21.4 20.8   layer install ms: 4.5 4.1 3.6 3.7 4.3
servlet all      edit->ready ms: 3911 5529 2250 4076 3855   child ms: 27.4 25.5 22.8 20.8 19.6   layer install ms: 4.7 4.0 4.3 3.6 3.7
vaadin  all      edit->ready ms: 3796 4227 3981 3796 3982   child ms: 166.4 189.7 166.0 165.5 160.1   layer install ms: 25.6 35.4 27.3 24.8 22.9
```

| Metric (median, reloads 2–6) | Servlet `classes` | Servlet `all` | Vaadin `all` |
|---|---:|---:|---:|
| Archives in layer / class entries | 1 / 39 | 1 / 39 | 69 / 5337 |
| Edit → ready | 3888 ms | 3911 ms | 3981 ms |
| ↳ edit → `Changes detected` (macOS polling watcher) | 2057 ms | 2032 ms | 1648 ms |
| ↳ recompile (`signalled after`) | 1767 ms | 1694 ms | 2040 ms |
| **Child-side reload** | **21.4 ms** | **22.8 ms** | **166 ms** |
| ↳ shutdown + reset | 1.3 ms | 1.3 ms | 2.6 ms |
| ↳ layer install | 4.1 ms | 4.0 ms | 25.6 ms |
| ↳↳ ModuleFinder + findAll | 1.6 ms | 1.6 ms | 10.1 ms |
| ↳↳ resolveAndBind | 1.5 ms | 1.5 ms | 7.2 ms |
| ↳↳ VaubanClassLoader.forLayer (open + index) | 0.8 ms | 0.7 ms | 5.1 ms |
| ↳↳ defineModules | 0.1 ms | 0.1 ms | 2.8 ms |
| ↳ configure | 1.3 ms | 1.2 ms | 1.6 ms |
| ↳ container start | 14.4 ms | 15.4 ms | 135.8 ms |
| First request after reload | 2.3 ms | 2.4 ms | 27.5 ms |

For the Vaadin case, a JFR recording over 10 reloads (`settings=profile`, stack depth 1024) splits container
`start` into Vaadin/Atmosphere's own init (~20 %), Foy's run-time Class-File `@HandlesTypes` scan and resolve
(~18 %), weaving analysis at class definition (~10 %), and `ConfigValues.withoutCredentials` regex masking (~6 %).
Within the layer, `ModulePath.findAll` (automatic-module package derivation) is the largest item, and
`promoteServices` runs 283 times for 69 modules.

### Delta vs previous run (2026-05-28, M1 process-restart baseline)

The two runs differ in the reload approach (in-JVM layer swap now, process respawn then), the example (Foy
Servlet vs Cassini REST), the Maven version (3.9.16 vs 4.0.0-rc-5) and the machine, so only the order of
magnitude compares:

| | 2026-05-28 (respawn, REST) | 2026-10-14 (in-JVM, Servlet `classes`) |
|---|---:|---:|
| Recompile (`mvn process-classes`) | ~1.5 s | 1.77 s |
| Runtime-side swap (stop + start) | ~320 ms (drain/stop ~150 + new JVM ~170) | **21 ms** (−93 %) |
| Host total comparable to `Reloaded in` (recompile + signal + child) | 1812 ms p50 | ~1.82 s |

The in-JVM swap removed nearly all of the runtime-side cost. The recompile, and the ~2 s macOS watcher latency
that the 2026-05-28 entry did not count, now account for more than 99 % of edit → ready.

### Decision (criterion 3)

The archive caches (a descriptor cache with memoized service promotion, JarFile and class-index reuse, and
`Configuration` reuse when only `target/classes` changed) could recover about 19–21 ms of the Vaadin layer
install's 25.6 ms. That is about 0.5 % of edit → ready, so the reader cache planned in the spec is dropped.
Criterion 3 becomes the measured state, which is already met: a Vaadin child-side reload of ≤ 150 ms median, and no
Servlet regression (≤ 23 ms child-side, ≤ 4.5 ms layer install). Edit → ready is 1.02× between the Vaadin and the
Servlet cases. The time to win is on the Maven side, in the watcher latency and the recompile.

---

## 2026-05-28 — `vidocq:dev` reload time (M1 baseline)

Initial measurement after landing the `vidocq:dev` Mojo (Approach A, fast
process-restart). The goal is twofold:
- give M2 (decide whether Approach B is worth building) a concrete number to
  compare against;
- establish a baseline so any future optimisation (`mvnd`, Maven daemon, smarter
  incremental compile, etc.) has something to beat.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | macOS 26.5 (Darwin 25.5.0), Apple silicon |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`) |
| Maven    | 4.0.0-rc-5 via `./mvnw` |
| Command  | `cd vidocq-runtime-examples/vidocq-runtime-cassini-rest-example && ../../mvnw -ntp vidocq:dev -Dvidocq.mainModule=io.vidocq.runtime.examples.rest -Dvidocq.mainClass=io.vidocq.runtime.examples.rest.RestExampleApp` |
| Edit     | `echo "// edit" >> TodoResource.java` (semantically inert, forces watcher) |

### Results

`Reloaded in <X> ms` lines reported by the Mojo across 6 consecutive cycles
(first reload after Mojo startup excluded as warm-up):

```
Reloaded in 1806 ms (pid=83523)
Reloaded in 1801 ms (pid=83878)
Reloaded in 1899 ms (pid=84064)
Reloaded in 1812 ms (pid=84245)
Reloaded in 1812 ms (pid=84452)
Reloaded in 1832 ms (pid=84637)
```

| Metric  | Value |
|---------|------:|
| min     | 1801 ms |
| p50     | 1812 ms |
| p90     | 1899 ms |
| max     | 1899 ms |

Cold child-JVM boot itself, as reported by `VidocqBootstrap`:
`Vidocq - Started in 105–110 ms (process running for ~165 ms)`.

### Breakdown (approximate)

The total ~1.8 s of `Reloaded in …` covers:
- `mvn process-classes` invocation: ~1.5 s (dominated by Maven CLI startup)
- chappe drain + JVM stop: ~150 ms
- new JVM `--module-path` start to `Started in 105 ms`: ~170 ms

So the runtime-side reload is fast; the headline figure is bottlenecked by the
Maven shell-out, not by Vidocq.

### Delta vs previous run

First measurement — no previous data.

### Decision input for M2 (A vs B)

Sub-2 s reload on a real REST example, with zero risk of class-loader leaks or
ScopedValue pinning, is comfortably good enough for an MVP dev mode. Approach
B (in-VM `ModuleLayer`) would only become attractive once we hit ~500 ms, and
the obvious next stop is `mvnd` (Maven Daemon) which historically cuts the CLI
overhead by ~10×. That experiment is the next milestone, not B.

---

## 2026-10-14 — dependency codegen selection, with and without the memo (#246)

`vidocq:generate` decides, for every dependency jar, which bricks want it
(`DependencyCodegenSelection.decide`): resource lookups, then a byte search of
every class file when no resource hint matches. That ran on every build and
every `vidocq:dev` recompile. The memo (`<cacheDir>/selection/<sha256>`, keyed
on the jar's SHA-256 and the hints' digest) stores the decision, so a jar is
searched once per (jar, hints); a memoized build still hashes each jar.

### Setup

| Field    | Value |
|----------|-------|
| Hardware | Apple M5 Max, 128 GB, macOS 27.0.1 (Darwin 27.0.0) |
| JVM      | Temurin 25 (`Temurin-25+36-LTS`) |
| Jars     | the 72 jars under `com/vaadin` of the Vaadin spike's local repository (22.6 MB in total; 2 selected by Foy) |
| Hints    | Foy's `dependency-codegen.properties` |
| Harness  | throwaway `SelectionBench.java` (not committed): walks the jars, calls `decide` per jar, times each full pass; fresh JVM per run, 3 runs per mode |
| Command  | `java -cp vidocq-runtime-maven-plugin/target/classes:<plugin classpath> SelectionBench.java <m2>/com/vaadin <baseline\|memo\|memowarm> <passes> <memo dir>` |

Modes: `baseline` = `decide(jar, hints)`; `memo` = memoized lookup on an empty
memo (pass 0 searches and writes); `memowarm` = memoized lookup on the memo the
previous runs wrote, in a fresh JVM: what every build after the first sees.

### Results (ms per pass over the 72 jars)

```
baseline  run1: 94 65 65 64 65   run2: 77 65 65 65 63   run3: 78 65 65 65 64
baseline  run4: 83 70 70 69 69   run5: 76 65 64 64 64   run6: 75 65 64 64 64
memo      run1: 140 19 15 14 13  run2: 129 19 15 14 13  run3: 129 18 15 14 13
memowarm  run1: 31 18 14         run2: 31 18 14         run3: 31 18 14
```

Per build (fresh JVM, first pass): 75–94 ms searched, 31 ms memoized (about
2.5–3× less); the first build of a new jar set pays 129–140 ms once (search +
hash + write). Later passes in the same JVM: 64–70 ms → 13–19 ms. The remaining cost is the jars' SHA-256.

### Delta vs previous run

First measurement — no previous data.

## 2026-10-16 — GraalVM native-image experiment: the Foy Servlet example, JVM vs native cold start and RSS

First end-to-end native build of an application on the assembled runtime
(`vidocq-runtime-foy-servlet-example`: Chappe + Foy + Vauban, servlets, a filter, a
listener, `@SessionScoped` basket, FORM login). No Vidocq, Vauban or Foy code was
changed: the `Vidocq.ensureLayer` fallback ("No Vauban application layer could be
created … booting directly") is the path a native image takes, and it works. Three
things the Vauban application layer does at run time had to be done at build time by
hand; they are the backlog of the `vidocq-runtime-native-extension` item in
`ROADMAP.md`.

### Setup

| Field     | Value |
|-----------|-------|
| Hardware  | Apple M5 Max, 18 cores, 128 GB; macOS 27.0.1 (Darwin 27.0.0) |
| Container | Docker 29.8.1, `--platform linux/arm64`, `ghcr.io/graalvm/native-image-community:25-ol9` (GraalVM CE 25.0.2+10.1, Oracle Linux 9); JVM and native both run in this container |
| JVM       | GraalVM's JDK `25.0.2+10-jvmci-b01` (HotSpot), default flags, no AOT cache |
| Native    | `native-image` 25.0.2, Serial GC, `-march` default (armv8.1-a), no PGO, `-H:+StaticExecutableWithDynamicLibC` |
| Commit    | `5d3f4982` (main), example built with `-Dvidocq.package.layer=false` |

### Exact commands

```bash
# 1. legacy distribution (everything in lib/, launcher = --module app/BistroApp)
./mvnw -ntp -pl vidocq-runtime-examples/vidocq-runtime-foy-servlet-example package vidocq:package -DskipTests -Dvidocq.package.layer=false
# 2. freeze into module-info what the application layer does at run time (promoteServices + exportToRuntime):
#    exports/opens io.vidocq.runtime.examples.servlet; provides io.vidocq.foy.spi.gen.WebComponent with the 7 *$$FoyComponent;
#    provides io.vidocq.vauban.api.VaubanComponentProvider with _VaubanComponents
javac --module-path lib --patch-module io.vidocq.runtime.examples.servlet=lib/<app>.jar -d mi module-info.java && jar --update --file lib/<app>.jar -C mi module-info.class
# 3. reachability metadata: tracing agent on the JVM while replaying src/test/http/bistro.http (menu, basket, login, kitchen, logout)
java -agentlib:native-image-agent=config-output-dir=meta-agent --module-path lib -m io.vidocq.runtime.examples.servlet/io.vidocq.runtime.examples.servlet.BistroApp
#    plus meta/reflect-config.json (BistroApp constructors) and meta/resource-config.json:
#    patterns ".*\.properties$", ".*\.list$", ".*\.xml$", "META-INF/.*", "io/vidocq/.*\.class$" (Vauban's index reads class bytes at boot)
# 4. native image (in the GraalVM container, /work = the lib/ + meta dirs)
native-image --module-path /work/lib -m io.vidocq.runtime.examples.servlet/io.vidocq.runtime.examples.servlet.BistroApp -o /work/servlet-native \
  --no-fallback --add-exports io.vidocq.runtime.examples.servlet/io.vidocq.runtime.examples.servlet=<runtime,foy,vauban modules> \
  -H:+UnlockExperimentalVMOptions -H:+StaticExecutableWithDynamicLibC -H:ConfigurationFileDirectories=/work/meta,/work/meta-agent
# 5. five cold launches each; per run: launch -> first "GET /" answer (10 ms polling), "Started in", VmRSS after 1.5 s idle
```

Build: 20–24 s wall, peak RSS 2.8 GB, 8,546 reachable types; binary 45.3 MB.

### Results (5 cold launches each, same container)

```
run, launch->HTTP 200 (ms), Started in (ms), VmRSS (kB), threads
native  1,  18,  8.6, 45540,  9      jvm  1, 310, 193.8, 258268, 40
native  2,  34, 21.4, 45364, 10      jvm  2, 306, 178.2, 266996, 43
native  3,  37, 18.6, 45352, 10      jvm  3, 298, 175.7, 228736, 40
native  4,  38, 19.5, 45440,  9      jvm  4, 300, 176.1, 262732, 38
native  5,  39, 20.6, 45524, 10      jvm  5, 300, 175.7, 267140, 41
```

| Median                         | JVM      | Native   | Native vs JVM |
|--------------------------------|---------:|---------:|--------------:|
| Launch → first HTTP 200        | 300 ms   | 37 ms    | ×8.1 faster   |
| `Started in` (runtime)         | 176 ms   | 19 ms    | ×9.3 faster   |
| RSS idle                       | 255 MiB  | 44 MiB   | −83 %         |
| Threads                        | 40       | 10       |               |
| Deliverable                    | 2.8 MB of jars + a JDK | 45.3 MB binary | |

The full `bistro.http` scenario (menu 200, basket add/order through the session, kitchen
login form, `j_security_check` 302, kitchen as chef, logout 303) passes identically on
the native binary.

### Delta vs previous run

First run of this measurement. The only earlier native figure is Chappe alone
(`chappe/BENCHMARKS.md`, 2026-05-18, Linux x86_64): 37.1 MB image, 3.0 MiB RSS — a
different scope (HTTP server without the runtime, Vauban or Foy).

### Notes

- Failures met on the way, in order: (1) `Class.forName` of the bean classes listed in
  `vauban-beans.list` and of `jakarta.enterprise.context.SessionScoped` — reachability
  metadata; (2) `IllegalStateException: module … does not export … to io.vidocq.runtime.core`
  — `exportToRuntime` is done by the layer controller on the JVM; (3) Foy's
  `WebComponentRegistry` did not see the `$$FoyComponent` companions (tier 1 is the
  `ServiceLoader` view, which needs `provides` in a named module; tier 2 needs the package
  exported for `publicLookup`) and fell back to tier 3, `HiddenFactoryEmitter` →
  `defineHiddenClassWithClassData`, which Native Image refuses. The enriched descriptor
  fixes (2) and (3) at once.
- `io/vidocq/.*\.class$` as resources is a workaround: `ContainerScanner` indexes the
  listed beans from their class bytes at boot. Serialising the index at build time would
  remove it (and shrink the binary: with every `.class` of the module path embedded the
  image was 237 MB; restricted to `io/vidocq/**` it is 45 MB).
- The 18 ms first native run is the warm-page-cache outlier; the median is quoted.
- JVM baseline is the plain launcher: no CDS/AOT cache, default heap sizing in a
  container that reports 16.8 GB — hence the 255 MiB idle RSS.
- Numbers are Docker on Apple Silicon (arm64); not comparable with the x86_64 shootout.
