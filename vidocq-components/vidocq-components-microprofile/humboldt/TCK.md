# Humboldt — MicroProfile Telemetry TCK status

## MicroProfile Telemetry 2.2 (TCK 2.2, the final of MicroProfile 7.2)

Date: 2026-12-01 — the final TCK `2.2`, published on Maven Central on 2026-11-30, OpenTelemetry 1.67.0,
instrumentation-annotations 2.31.1, semconv 1.44.0. The three final TCK jars hold the same classes and resources as
`2.2-RC3`: only `META-INF/LICENSE` and `NOTICE` changed, and their POMs only by version (parent `microprofile-parent`
3.7 to 3.9, release plugins only).
Command: `./mvnw -P tck,tck-official -pl vidocq-components/vidocq-components-microprofile/humboldt/humboldt-tck test`
from the root of the monorepo (the `ci.tck.command` of Humboldt's POM).

```
Tests run: 85, Failures: 0, Errors: 0, Skipped: 0
```

Before, on TCK 2.2-RC3: 2026-10-29 — OpenTelemetry 1.67.0, instrumentation-annotations 2.31.1, semconv 1.44.0 (first run 2026-10-04 on
OpenTelemetry 1.66.0, same result).
Command: `./run-official-tck-telemetry-2.2.sh all`.

```
Tests run: 85, Failures: 0, Errors: 0, Skipped: 0
```

New in 2.2 and covered: `code.function.name` on `@WithSpan` spans, `@WithSpan(inheritContext = false)`.

The next section is the **MicroProfile Telemetry 2.1** history (TCK 2.1, last run 2026-06-24), kept as is.
The runner architecture and challenge format sections after it apply to both versions.

## MicroProfile Telemetry 2.1 (history)

### Target

100% official TCK compliance for **MicroProfile Telemetry 2.1** across the 3 suites
(tracing + metrics + logs), with `OTEL_*` / `MP_TELEMETRY_*` configuration,
propagation W3C TraceContext + Baggage.

### TCK coordinates (M7.1 audit — 2026-05-21)

✅ **Public Maven Central** — no non-public manual install required:

| Signal | Artifact |
|---|---|
| Tracing | `org.eclipse.microprofile.telemetry:microprofile-telemetry-tracing-tck:2.1` |
| Metrics | `org.eclipse.microprofile.telemetry:microprofile-telemetry-metrics-tck:2.1` |
| Logs | `org.eclipse.microprofile.telemetry:microprofile-telemetry-logs-tck:2.1` |

❌ No single `microprofile-telemetry-tck:2.1` aggregator — it is split into 3.

❌ No separate `microprofile-telemetry-api:2.1` JAR — the MP Telemetry spec
2.x delegates entirely to the public OTel API (no MP-specific classes
except for the `@WithSpan` annotation from
`io.opentelemetry.instrumentation:opentelemetry-instrumentation-annotations`).

### TCK stack

**TestNG + Arquillian + ShrinkWrap** (not JUnit). The TCK brings its own
copy of `io.opentelemetry:opentelemetry-sdk` for its internal fixtures
(`InMemorySpanExporter`, etc.) — that is OK on the runner side (`humboldt-tck` is
gated behind the `tck` Maven profile), it does not pollute the Humboldt
application code in production.

### Status

**100 % PASS (2026-06-24 re-validated)** — TCK MicroProfile Telemetry 2.1 (tracing suite) fully green:

```
Tests run: 85, Failures: 0, Errors: 0, Skipped: 0
```

| Signal | Status | Notes |
|---|---|---|
| Tracing | ✅ **85/85 PASS** | Full official TCK suite — 100% applicable |
| Metrics | ✅ SDK M4b delivered | Long/Double Counter/Gauge/Histogram + Observable + JVM metrics instruments; no dedicated TCK tests in `microprofile-telemetry-metrics-tck:2.1` |
| Logs | ✅ SDK M5b delivered | JulHandler + log bridge; `mptelemetry.tck.log.file.path` wired; no dedicated TCK tests in `microprofile-telemetry-logs-tck:2.1` |
| Baggage | ✅ W3C propagator delivered in M3 | |
| Config | ✅ OTEL_* / MP_TELEMETRY_* vars delivered in M6c | |

#### Run history

| Date | PASS | FAIL | SKIP | Notes |
|---|---|---|---|---|
| 2026-05-24 | **85** | 0 | 0 | M7c final run — 100% PASS |
| 2026-06-24 | **85** | 0 | 0 | Re-validated — confirmed 100% PASS |

### M7 roadmap

#### M7a — Scaffold (✅ completed)
- pom `humboldt-tck/` Model 4.0.0 standalone outside-reactor
- arquillian.xml placeholder + tck-suite.xml TestNG
- HumboldtTckSmokeTest : valide classpath + AutoConfiguredHumboldt fonctionnel
- Script `run-official-tck-telemetry-2.1.sh` at the root

#### M7b — Humboldt Arquillian adapter (✅ completed)

`HumboldtDeployableContainer` + `HumboldtCdiEnricher` + `CassiniHarness` HTTP
+ `HumboldtTelemetryProducers` CDI + bridge OTel SDK `withExtraSpanExporter`.

#### M7c — Run + triage (✅ completed — 85/85 PASS)

##### Final run (2026-05-24) — `mvn -Ptck-official test`

```
Tests run: 85, Failures: 0, Errors: 0, Skipped: 0
```

**85/85 PASS — 100%** on the official tracing suite.

Complete progression of the 2026-05-21→24 session (5 → 85 PASS, +1600%):

| Step | Action | Δ PASS |
|---|---|---|
| M7c.4 | Bump commons-io 2.16.1 — no more `Tailer.builder` error `Tailer.builder` | infra |
| M7c.1 | `HumboldtTelemetryProducers` CDI (Tracer/Span/Baggage/Meter/Logger) | +~12 |
| M7c.2 | `CassiniHarness` HTTP + `HTTPContext` port — 0 `@ArquillianResource URL` error | +~20 |
| M4b | Variants Long/Double Counter/Gauge/Histogram + Observable + JVM metrics | +23 |
| M5b | JulHandler → log bridge ; `humboldt-tck-logs.txt` wired | +3 |
| M7c.5-6 | Cyrano + cassini-client integration in the Arquillian container | +6 |
| M7c.7 | CLIENT filters in humboldt-rest (`ClientRequestFilter`/`ClientResponseFilter`) | +6 |
| M7c.8 | `http.route` via `UriInfo.getMatchedTemplates()` | +1 |
| M7c.9 | CDI `@RequestScoped` Span/Baggage proxy | +2 |
| M7c.10-12 | B3/Jaeger propagators, SPI Propagator/Sampler, auto-instrumentation MP Rest Client | +8 |
| M7c (final) | BCE `@WithSpan` + `@SpanAttribute` on parameters, `HumboldtTckExecutor` SPI | +4 |

##### Quality gate

**100 % de tests applicables PASS** ✅

## Runner architecture

Since 2026-07-15 (TCK harmonisation across the Vidocq workspace), `humboldt-tck` is
**in-reactor, gated behind the `tck` Maven profile** of `humboldt-parent` — same
pattern as the `vidocq-runtime-tck-*` runners and the dirac pilot. A plain
`mvn install` neither downloads nor runs anything TCK-related.

Historically the module was a standalone out-of-reactor POM, to work around the
ShrinkWrap Maven Resolver 3.3 incompatibility (transitive TCK deps) which could not
parse Model 4.1.0 POMs. That constraint disappeared with the workspace migration to
Maven 3.9.16 / Model 4.0.0.

## Challenge format (template)

When an official TCK test is disabled because of a spec interpretation
that is non-portable, a dubious TCK environment, or an out-of-scope reason:

```
### [TCK-N] NomDuTest
- **Category**: spec interpretation / TCK environment / out-of-scope
- **Date**: YYYY-MM-DD
- **Justification**: why the test is disabled / contested
- **Upstream action**: issue opened? PR proposed? link
- **When to reactivate**: reactivation condition
```

---

_No functional challenge — 100% of the official suite passes._
