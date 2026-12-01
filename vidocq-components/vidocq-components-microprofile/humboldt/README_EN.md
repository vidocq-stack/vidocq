# Humboldt

> *Alexander von Humboldt (1769–1859) — Prussian polymath, naturalist, explorer. The man who made the founding gesture of modern observability: observe simultaneously, measure rigorously, correlate across layers. On Chimborazo in 1802 he recorded jointly pressure, temperature, magnetism, humidity, fauna, flora — and drew the first isothermal maps. OpenTelemetry, in modern Java SE.*

**Humboldt** is the MicroProfile Telemetry 2.2 implementation (OpenTelemetry 1.66) of the [Vidocq](https://codefloe.com/Vidocq) ecosystem. Distributed tracing, metrics and logs, on top of the [OpenTelemetry](https://opentelemetry.io/) public API — **without embedding `opentelemetry-sdk` or third-party exporters**.

> 🇫🇷 French version: [README.md](README.md)

## Status

**MicroProfile Telemetry 2.2 implemented (OpenTelemetry 1.66). Official TCK 2.2 (the final of MicroProfile 7.2): 85/85 PASS (2026-12-01; 2.2-RC3: 85/85 on 2026-10-04).** The 2.1 TCK passed 85/85 on 2026-06-24. See [`TCK.md`](TCK.md).

See [`PLAN.md`](PLAN.md) for the detailed roadmap M0 → M9, and [`tasks/todo.md`](tasks/todo.md) for task tracking.

## Scope

- ✅ Traces (W3C TraceContext, samplers, `@WithSpan`)
- ✅ Metrics (Counter, Histogram, UpDownCounter, async Gauge, ExponentialHistogram)
- ✅ Logs (JUL/SLF4J bridge to OTel Log records)
- ✅ Configuration `OTEL_*` / `MP_TELEMETRY_*` via [Ravel](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-microprofile/ravel) (MicroProfile Config)
- ✅ **OTLP/HTTP** exporter, `http/protobuf` (default) or `http/json`, via the JDK `HttpClient`; encoders hand-written, no runtime dependency
- ✅ Jakarta REST auto-instrumentation via [Cassini](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/cassini) + CDI via [Vauban](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban)
- ✅ **OTLP/gRPC** exporter (`grpc`, port 4317), module `humboldt-exporter-otlp-grpc`, on Chappe's gRPC client `chappe-grpc-client`; opt-in jar, brought by the Vidocq Telemetry extension
- ❌ No JVM bytecode agent (instrumentation via APT + Class-File API at build time, never hot)
- ❌ No Netty / grpc-java / OkHttp / Guava dependency

## Differentiation vs SmallRye Telemetry

| | SmallRye | **Humboldt** |
|---|---|---|
| Runtime dependencies | ~25 jars (otel-sdk, exporter-otlp, grpc-java, netty, guava, protobuf, perfmark, …) | **6 jars** (`opentelemetry-api`, `-context`, `-semconv`, `protobuf-java`, humboldt-*, `microprofile-telemetry-api`) |
| Runtime reflection | yes (Weld + OTel reflection) | **no** — APT + Class-File API at `process-classes` |
| Virtual threads pinning | risk (`ThreadLocal` Context) | **no** — `ScopedValue<Context>` (JEP 506) |
| AOT-ready (GraalVM, Leyden) | partial | **yes** by design |
| OTLP transport | gRPC or HTTP | **HTTP**, protobuf or JSON, and **gRPC** via the native `chappe-grpc-client` (no grpc-java, no Netty) |

## Getting started

```bash
# Prerequisites: sdkman with Java 25 + Maven 3.10.0
sdk env
./mvnw -ntp install -DskipTests
```

## Documentation

- 📖 [Detailed implementation plan](PLAN.md) (1190 lines — metaphor, scope, dep arbitrage, architecture, codegen, Java Modules, milestones)
- 🇬🇧 [English Antora documentation](docs/en/modules/ROOT/pages/index.adoc)
- 🇫🇷 [French Antora documentation](docs/fr/modules/ROOT/pages/index.adoc)
- 🐛 [Bugs](BUG.md)
- 📊 [Benchmarks](BENCH.md)
- 🎯 [TCK status](TCK.md)
- 🗺️ [Roadmap](ROADMAP.md)

## License

[EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later](LICENSE).
