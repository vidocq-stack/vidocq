# Humboldt — Bug registry

> Every reproducible bug (internal issue, regression, incorrect behavior not yet fixed) must be tracked here. See the workspace root `CLAUDE.md` for the convention.

## Entry format

```
### [HBT-N] Short title
- **Date**: YYYY-MM-DD
- **Component**: humboldt-api / humboldt-sdk-trace / …
- **Status**: OPEN / INVESTIGATING / FIXED / WONTFIX
- **Affected**: affected version(s) (e.g. 0.1.0-SNAPSHOT)
- **Symptom**: description of the observed error
- **Reproduction**: minimal steps to reproduce
- **Root-cause hypothesis**: root-cause diagnosis (when known)
- **Fix**: PR link or applied fix
```

---

### [HBT-2] cassini-cdi-vauban never activates RequestContext around an HTTP dispatch

- **Date**: 2026-05-24
- **Component**: cassini-cdi-vauban
- **Status**: FIXED (cassini-cdi-vauban commit `00:53 2026-05-24`)
- **Affected**: cassini-cdi-vauban 0.1.0-SNAPSHOT
- **Symptom**: any `@RequestScoped` resource (= any `@Path` class after the Cassini BCE) throws `ContextNotActiveException: RequestScope is not active` when invoking a resource method.
- **Reproduction**: see HBT-1 — trigger BaggageTest before the workaround.
- **Cause**: `cassini-cdi-vauban` contains no call to `VaubanContainer.requestContext().activate()` around HTTP dispatches. `@RequestScoped` beans therefore can never be instantiated.
- **Applied fix**: new `VaubanRequestScopeFilter` (`@Provider @PreMatching @Priority(Integer.MIN_VALUE)`)
  which implements both `ContainerRequestFilter` (activate) and `ContainerResponseFilter` (deactivate).
  Auto-injected in production via `VaubanBeanProvider.getResourceClasses()` (singleton returned
  by `getBean()`). For test harnesses that do not use `CassiniStackBuilder.beanProvider(...)`
  (case of `humboldt-tck/CassiniHarness`), the constructor is public — register manually via
  `.provider(new VaubanRequestScopeFilter(container))`.
- **Validation** : Cassini Jakarta REST 4.0 TCK = 2535/2535 PASS (contract respected, 0 regression).
  humboldt MP Telemetry 2.1 TCK = 19/43/23 (equivalent to the previous workaround fix, but now
  activation is handled by cassini-cdi-vauban rather than by an ad-hoc humboldt-tck Handler).

---

### [HBT-1] Cassini @Path → @RequestScoped BCE not applied to beans added at runtime via Vauban addBeanClass

- **Date**: 2026-05-24
- **Component**: humboldt-tck (Vauban runtime + cassini-cdi-vauban BCE interaction)
- **Statut** : FIXED (humboldt-tck commit `00:25 2026-05-24`)
- **Affected**: humboldt-tck 0.1.0-SNAPSHOT, vauban 0.1.0-SNAPSHOT, cassini-cdi-vauban 0.1.0-SNAPSHOT
- **Symptom**: `cdi.select(BaggageResource.class)` throws `UnsatisfiedResolutionException:
  No bean found for type: ...BaggageResource`. The class has `@Path` but no
  explicit CDI scope — the BCE `CassiniScopeExtension.addDefaultScope()` expected to add
  `@RequestScoped` is NOT executed for classes registered via
  `VaubanContainerBuilder.addBeanClass()` en runtime. Consequence: TCK resources
  TCK with `@Inject Baggage/Tracer/Span/...` receive `null` → NPE → HTTP 500.
- **Reproduction** :
  1. `cd humboldt && ./run-official-tck-telemetry-2.1.sh -Dtest=BaggageTest`
  2. Observe in stderr logs: `Baggage Resource Exception: NullPointerException
     Cannot invoke "Baggage.getEntryValue" because "this.baggage" is null`
  3. `cdi.select(BaggageResource.class)` (from CassiniHarness) confirms
     `UnsatisfiedResolutionException`.
- **Root-cause hypothesis**: Vauban applies `@Enhancement` BCEs at compile time via
  APT processor. Classes added by `addBeanClass(Class)` at runtime are
  registered in the BeanManager but do NOT go through the
  enhancement phase → their annotations are not mutated → `@Path` classes without
  scope are ignored by bean discovery (Vauban requires an explicit CDI scope
  to consider a class a bean).
- **Affected tests (FAIL HTTP 500)**: BaggageTest, baggageBeanChange, and
  probably any test that POSTs/GETs a TCK resource with a CDI-typed `@Inject`
  (testIntegrationWithJaxRsClient*, testIntegrationWithMpRestClient*).
- **Applied fix**: Vauban already has the runtime mechanism to apply BCEs
  `@Enhancement` to "unprocessed" classes (`BceProcessor.processEnhancementOnly` line 742
  of `VaubanContainerBuilder`), but ONLY if the BCE is in the bean classes set.
  `addBeanClass()` does not scan the ServiceLoader `META-INF/services`. Fix: add a
   line in `HumboldtDeployableContainer.deploy()` that explicitly declares
   `CassiniScopeExtension.class` via `addBeanClass()`. The BCE becomes discoverable and
   applies its `@Enhancement`, which adds synthetic `@RequestScoped` to `@Path` classes
  of the WAR.
- **Validation**: `BaggageTest.baggage` PASS (vs FAIL before). TCK run goes from 16 → 19 PASS.
- **Follow-up**: a generic Vauban fix (automatically scanning BCEs via ServiceLoader
  in `build()` even without `scanLocal()`) would be cleaner — separate Vauban task.

---

### [HBT-3] Java Modules workaround in `humboldt-rest` via manual copying of compile-scope JARs

- **Date** : 2026-05-25
- **Component**: humboldt-rest/pom.xml
- **Status**: FIXED (commits cdd8901 and a2a7b55, 2026-10-07)
- **Affected**: humboldt 0.1.0-SNAPSHOT → 0.3.0
- **Fix**: cdd8901 removed the `maven-dependency-plugin` copy into `target/javamodules/` and the manual
  `--module-path` compiler arguments (Maven resolves the module path natively). a2a7b55 replaced the
  non-modular `microprofile-rest-client-api` (automatic module `microprofile.rest.client.api`, the reason
  for the late module-info compilation) with cyrano's `io.vidocq.cyrano.mp.rest.client.api`, and moved
  `module-info.java` back to `src/main/java` (humboldt#18).
- **Evidence**: `grep -n "javamodules\|module-path" humboldt-rest/pom.xml` finds nothing, and with the
  descriptor in `src/main/java` and no `useModulePath` override, the `humboldt-rest` tests run on the module path.
- **Symptom**: `humboldt-rest/pom.xml` uses `maven-dependency-plugin` (phase `initialize`)
  to copy compile-scope JARs (`humboldt-propagator-w3c`, `humboldt-otel-api`,
  `humboldt-otel-context`) into `target/javamodules/`, then passes
  `--module-path ${project.build.directory}/javamodules` manuellement au compilateur javac.
  This workaround is limited to the `humboldt-rest` submodule (the other Humboldt modules
  do not seem affected).
- **Reproduction** :
  ```bash
  grep -n "javamodules\|module-path" humboldt/humboldt-rest/pom.xml
  # reveals maven-dependency-plugin + compilerArgs
  ```
  Remove the config and recompile `humboldt-rest` to observe `module not found` errors.
- **Root-cause hypothesis**: the OTel modules (`opentelemetry-api`, `opentelemetry-context`)
  and the copied intermediate Humboldt modules do not have a `module-info.class` recognized by
  `maven-compiler-plugin` 4.x. Copying them into `target/javamodules/` allows javac to
  resolve them as automatic modules from the JAR filename.
- **Proposed fix**: check whether `opentelemetry-api` 1.x publishes a Java Modules descriptor
  explicitly in recent versions; wrap if needed. Investigate why
  `humboldt-propagator-w3c` and `humboldt-otel-*` (internal modules) are not resolved
  natively — they should have their own `module-info.class`.

---

## BUG-20270101-250 — A request target could add a series to the HTTP server duration histogram

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-url-scheme-metric)
- **Severity**: medium
- **Module**: humboldt-rest
- **Symptom**: `HumboldtServerRequestFilter` took `url.scheme` from the base URI of the request, and `HumboldtServerResponseFilter`
  put it as a label of `http.server.request.duration`. On a transport that takes the scheme from an absolute-form request
  target (`cassini-jdk-http`) the scheme is any string the client sends, and the histogram aggregator keeps one series per
  distinct attribute set, never dropped: memory grew with the values sent. The same held for the path used as
  `http.route` when no `ResourceInfo` was available.
- **Minimal repro**: `ServerMetricLabelsTest` (three tests).
- **Cause**: the scheme and the fallback route were copied as they were into the attributes of a metric.
- **Fix**: the scheme is `http` or `https` in lower case, from the URI when it is one and from
  `SecurityContext.isSecure()` otherwise, and left out when unknown; the path stays the name of the span but is no
  longer the `http.route` of the histogram. Documented in the reference page ("Applied semantic conventions"). The
  aggregators of `humboldt-sdk-metric` still have no series limit: not done here.
## BUG-20270101-251 — A request target that is no URI gave a 500 and an ERROR log line with humboldt-rest installed

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-invalid-request-uri)
- **Severity**: low
- **Module**: humboldt-rest
- **Symptom**: on the Chappe transport, a request target that `java.net.URI` refuses (`|`, `{`, a bad `%` escape) is served,
  and only `Request.uri()` fails on it. `HumboldtServerRequestFilter` asked `getRequestUri()` on every matched request, so the
  `IllegalArgumentException` failed the request: `HumboldtSpanFinalizer` logged it at ERROR with its stack trace and answered
  500, at the rate a client chose. Without Humboldt the request is served.
- **Minimal repro**: `InvalidRequestTargetTest.a_request_uri_that_does_not_parse_does_not_fail_the_request`.
- **Cause**: the filter read the request URI for its query, and for the scheme, host and port when there is no base URI,
  with no guard.
- **Fix**: the filter reads the request URI through a guard; when it is no URI the span is started without the
  attributes the URI would give (`url.query`, and the base URI attributes when that is absent too), and the request goes on
  as it does without Humboldt.
## BUG-20270101-252 — The server span's context could stay on the thread for the next request

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-server-context-leak)
- **Severity**: low
- **Module**: humboldt-rest
- **Symptom**: the request filter made the server span current and only the response filter detached it. A request that leaves
  without its response filters (a resource method with an SSE sink, an error outside the resource method) left the
  context on the thread, and the next request that thread served (a servlet container's pool, a keep-alive
  connection) started from `Context.current()`: the stale span became its parent and its baggage was inherited. The
  span of the skipped request was never ended, so never exported.
- **Minimal repro**: `ServerContextLeakTest` (four tests).
- **Cause**: the scope and the span were closed by the response filter alone, and the context was extracted from
  `Context.current()`.
- **Fix**: the request filter registers an end-of-request action (`io.vidocq.cassini.requestCompleted`, chained with an
  action another filter registered) that closes the scope and ends the span when the response filter has not; the
  response filter and the action share `HumboldtServerResponseFilter.end`, which does nothing the second time. The
  incoming context is extracted from `Context.root()`.
## BUG-20270101-253 — Query strings were recorded whole on spans, exported and logged

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-url-redaction)
- **Severity**: low
- **Module**: humboldt-rest
- **Symptom**: `url.query` of a server span and the query of `url.full` of a client span held the raw query string, with
  the parameters that carry credentials in many protocols (`access_token`, `code`, `api_key`, the signature of a signed
  URL). The spans go to the exporters, the collector path and, with the `logging` exporter, to the application log.
- **Minimal repro**: `UrlRedactionTest` (the server, client and configuration tests).
- **Cause**: no value of the query was ever hidden.
- **Fix**: `UrlRedaction.query` replaces the value of a parameter whose name (compared without case, after
  percent-decoding) is in a fixed list (the names of the OpenTelemetry HTTP conventions and the usual credential names),
  or in the system property `humboldt.http.redacted-query-keys`, by `REDACTED`; the rest of the query is kept as it
  was. The configuration page says what the `logging` exporter writes. No key drops the query altogether.

## BUG-20270101-254 — url.full kept the user information of a URL whose host name java.net.URI does not take as server-based

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-url-redaction)
- **Severity**: low
- **Module**: humboldt-rest
- **Symptom**: the client filter dropped the user information of `url.full` only when `URI.getUserInfo()` was not null. For an
  authority that `java.net.URI` reads as registry-based (a host name with an underscore, as container service names
  have), `getUserInfo()` and `getHost()` are null while the string still holds `user:password@host`, so the URL was
  recorded as it stood.
- **Minimal repro**: `UrlRedactionTest.user_information_is_dropped_whatever_the_authority_looks_like`.
- **Cause**: the decision was taken on the parsed user information, not on the raw authority.
- **Fix**: the URL is rebuilt from its raw components (`UrlRedaction.url`), the authority cut at its last `@`, and it is
  never recorded from `URI.toString()` except for an opaque URI, which has no authority. The query keeps its raw
  encoding (the old rebuild decoded it).
## BUG-20270101-255 — A header the HTTP client refuses was quoted in the log at each export

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-otlp-http-log-secrets)
- **Severity**: low
- **Module**: humboldt-exporter-otlp-http
- **Symptom**: `otel.exporter.otlp.headers` entries were stored unchecked. The JDK client refuses a name or a value it
  cannot send (a control character, a character above U+00FF, a name written with a colon so that the credential falls
  before the first `=`) with an exception whose message quotes it, and that message was logged at each failed export.
  The gRPC exporters check their headers when they are built.
- **Minimal repro**: `OtlpHttpSenderHeaderTest`, `HumboldtAutoConfigureExportersTest.an_http_header_the_client_refuses_fails_the_start_naming_the_key_and_quoting_no_value`.
- **Cause**: no check of the headers of the OTLP/HTTP sender.
- **Fix**: `OtlpHttpSender.Builder.addHeader` refuses such a header with a message that quotes no value and a name only
  when it is a valid token; the start names `OTEL_EXPORTER_OTLP_HEADERS`. The sender also catches a refusal of the client
  at send time and logs a fixed text. **Behaviour change**: a configuration that started and logged each export as failed
  now stops the start, as it already does over gRPC.

## BUG-20270101-256 — The export failure messages of the OTLP/HTTP exporter quoted the path of the endpoint

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-otlp-http-log-secrets)
- **Severity**: low
- **Module**: humboldt-exporter-otlp-http
- **Symptom**: the warning of a lost batch, the line of a skipped one and the line "works again" named the export by
  the origin of the endpoint followed by its raw path, so the token of an ingestion URL
  (`https://collector/ingest/<token>/v1/traces`) went to the application log at each failure, although the
  documentation shows the origin only.
- **Minimal repro**: `OtlpHttpSenderLogTest.a_token_in_the_path_of_the_endpoint_is_in_no_message`.
- **Cause**: `OtlpHttpSender.exportTo` appended `endpoint.getRawPath()`.
- **Fix**: the message names the origin only. The gRPC exporters share the method and are unchanged (their endpoint has
  no path).
## BUG-20270101-257 — The message and stack trace of a request-entity read failure were recorded on the exported server span

- **Date**: 2027-01-01
- **Status**: FIXED (fix/humboldt-entity-read-span)
- **Severity**: low
- **Module**: humboldt-rest
- **Symptom**: `HumboldtEntityReadInterceptor` recorded a failure to read a request entity with `Span.recordException`,
  which stores `exception.message` and the printed stack trace. The message of a reader may quote the value it refused (JSON
  binding does), so what a client sent went to every reader of the tracing backend, although the span finalizer keeps that
  message out of the log for the same reason.
- **Minimal repro**: `ServerSpanFailureTest.the_span_records_the_type_of_a_read_failure_and_nothing_a_request_body_could_have_put_in_it`.
- **Cause**: the event was recorded whole whatever caused the failure.
- **Fix**: a failure the client caused (and a `WebApplicationException`) is recorded as an `exception` event with
  `exception.type` only; a failure on the server's side (linkage, module access, reflection) is recorded whole, as before.

## BUG-20260712-01 — hardcoded implementation version constant in the published api artifact

- **Date** : 2026-07-12
- **Statut** : FIXED (branch fix/build-derived-version — ships with the next release)
- **Module touché** : Humboldt.version() (humboldt-api/Humboldt.java)
- **Symptôme** : the artifact published on Maven Central as 0.2.0 reports a hardcoded
  "0.1.0-SNAPSHOT" implementation version — the constant was maintained by hand and never
  updated by the release train. Same class as vidocq BUG-20260704-01 (CLI banner).
- **Reproduction minimale** : read the constant from the published 0.2.0 jar.
- **Hypothèse de cause** : compile-time constant, no build filtering.
- **Investigations** :
  - 2026-07-12 : found by grepping for stale version strings after the issue #3 follow-up.
    Fixed: version.properties filtered by Maven next to the class, constant loaded at class
    init (same-module Java Modules resource, no opens). No longer compile-time-inlineable, which
    also protects future consumers from the javac inlining trap.

---

## BUG-20261004-01 — OpenTelemetry ComponentLoader service lookups fail on the module path

- **Date**: 2026-10-04
- **Status**: FIXED (commit 19479e2 on branch `pr/ybl/mp-7.2`, 2026-10-04)
- **Component**: humboldt-otel-context (`module io.opentelemetry.context`), humboldt-otel-interop
- **Affected**: humboldt 0.4.0-SNAPSHOT (OpenTelemetry 1.66 upgrade, branch `pr/ybl/mp-7.2`)
- **Symptom**: since OpenTelemetry 1.66, `opentelemetry-common` is shaded into humboldt-otel-context, so
  `io.opentelemetry.common.ServiceLoaderComponentLoader` lives in the explicit module
  `io.opentelemetry.context`. Its `load(Class)` calls `ServiceLoader.load(spiClass, classLoader)` from that
  named module, which declares no `uses` for the services OpenTelemetry components look up through it.
  On the module path any such lookup throws `java.util.ServiceConfigurationError: ... module
  io.opentelemetry.context does not declare 'uses'`. On the class path (the TCK set-up) everything works,
  which is why the official TCK stays green. Upstream the class sits in an automatic module, which may use
  any service, so plain OpenTelemetry does not hit this.
- **Minimal reproduction** (reported by the final branch review, not run here):
  1. Put humboldt-otel-interop, humboldt-otel-context and an OpenTelemetry exporter that sends over HTTP
     (`opentelemetry-exporter-otlp` + `opentelemetry-exporter-sender-jdk`) on the **module path**.
  2. Let `OtelSpiAutoConfiguration` create the exporter through its `ConfigurableSpanExporterProvider`:
     it passes a `MapConfigProperties`, whose `getComponentLoader()` is the `ConfigProperties` default
     `ComponentLoader.forClassLoader(...)`.
  3. exporter-common looks up its `HttpSenderProvider` through that `ComponentLoader` →
     `ServiceConfigurationError`.
- **Cause hypothesis**: the `uses` check of `ServiceLoader.load` applies to the module of the *caller*
  (`ServiceLoaderComponentLoader`), now an explicit module; the services it is asked to load belong to
  optional OpenTelemetry modules it cannot declare. The exporter builders also default to
  `ComponentLoader.forClassLoader(...)` (seen in the exporter-common 1.62 `HttpExporterBuilder` bytecode),
  so building an OpenTelemetry HTTP exporter directly on the module path is likely affected as well.
- **Suggested fix**: override `getComponentLoader()` in `MapConfigProperties` (humboldt-otel-interop) to
  return a `ComponentLoader` implemented in the interop module, which calls
  `getClass().getModule().addUses(spiClass)` and then `ServiceLoader.load(spiClass, classLoader)` — the
  `uses` check then applies to the interop module, and `Module.addUses` is allowed there because it is the
  caller's own module. (`Module.addUses` cannot be called on `io.opentelemetry.context` from outside it.)
- **Investigations**:
  - 2026-10-04: found during the final review of the MicroProfile Telemetry 2.2 / OpenTelemetry 1.66
    branch. Logged only; no fix on that branch.
  - 2026-10-04: reproduced in-repo by `MapConfigPropertiesModuleLayerTest` (humboldt-otel-interop). The
    bricks' surefire runs tests on the class path, where the lookup always works, so the test defines a real
    `ModuleLayer` from the module jars (humboldt-otel-interop and `io.opentelemetry.context` explicit, the
    OpenTelemetry autoconfigure SPI and trace propagators automatic) and looks services up through
    `MapConfigProperties.getComponentLoader()` from inside it. Before the fix every lookup threw
    `ServiceConfigurationError: ... module io.opentelemetry.context does not declare 'uses'`, both for a
    service the interop module declares (`ConfigurablePropagatorProvider`) and for one no module declares
    (`java.util.spi.ToolProvider`, standing for an exporter's `HttpSenderProvider`).
- **Fix**: the suggested one. `MapConfigProperties.getComponentLoader()` returned an `InteropComponentLoader`
  owned by humboldt-otel-interop (since removed: BUG-20261004-04 fixed the default loader, which
  `MapConfigProperties` now returns), which called `Module.addUses(spiClass)` on its own module, then
  `ServiceLoader.load(spiClass, classLoader)`. `OtelSpiAutoConfiguration` gives the SPI providers and
  customizers properties whose loader searches the discovery ClassLoader (the OpenTelemetry autoconfigure
  does the same); `new MapConfigProperties(map)` keeps the upstream default (the autoconfigure SPI's class
  loader). The OpenTelemetry OTLP exporter providers pass `config.getComponentLoader()` to their builders
  (`OtlpConfigUtil.configureOtlpExporterBuilder`, seen in the exporter-otlp 1.62 bytecode — the newest in the
  local repository), so exporters created through the SPI get the module-path-safe loader for their
  `HttpSenderProvider` lookup. Out of scope, still upstream behaviour: an OpenTelemetry exporter built directly on the
  module path without `setComponentLoader(...)` uses `ComponentLoader.forClassLoader(...)` and hits the same
  error; such code must pass a loader of its own. (Closed since by BUG-20261004-04: humboldt's own
  `ServiceLoaderComponentLoader` makes that default work on the module path too.)
- **Validation**: `MapConfigPropertiesModuleLayerTest` 3/3 (RED before the fix: 3 failures),
  `OtelSpiAutoConfigurationTest` 3/3, full reactor `./mvnw -ntp clean install` green, official TCK
  (2.2-RC3) 85/85 — that TCK runs on the class path, so it guards the class-path behaviour only.

---

## BUG-20261004-02 — the OTLP/JSON metric encoder drops double data points and synchronous gauges

- **Date**: 2026-10-04
- **Status**: FIXED (commit 5b03d5b on branch `pr/ybl/mp-7.2`, 2026-10-04)
- **Component**: humboldt-exporter-otlp-http (`OtlpJsonMetricEncoder`)
- **Affected**: humboldt 0.4.0-SNAPSHOT (and earlier)
- **Symptom**: `writeSum` and `writeGauge` only encode `LongPointData` (`if (!(p instanceof LongPointData lp))
  continue;`), so the `DoublePointData` produced by double counters, double up-down counters and double gauges
  (`DoubleSumAggregator`, `DoubleLastValueAggregator`) is exported as an empty `dataPoints` array. `writeMetric`
  also has no `case GAUGE`: a synchronous gauge (`InstrumentType.GAUGE`, built by `SdkLongGaugeBuilder` /
  `SdkDoubleGaugeBuilder`) is written with a name and no data field at all.
- **Minimal reproduction** (found by reading the code while fixing the non-finite doubles of the same
  encoder; not run): record a value on a `DoubleCounter`, or set a synchronous gauge, of an `SdkMeterProvider`
  whose reader exports through `OtlpHttpMetricExporter`, and look at the JSON body: no data point for it.
- **Cause hypothesis**: the encoder was written when humboldt-sdk-metric produced long points and
  histograms only (M4); double points and synchronous gauges came later and the encoder was not extended.
- **Suggested fix**: encode `DoublePointData` as `"asDouble"` (through `OtlpJsonCommon.appendDouble`, so that
  non-finite values stay valid JSON) in `writeSum`/`writeGauge`, and route `GAUGE` to `writeGauge`.
- **Investigations**:
  - 2026-10-04: logged during Task FC1 of the MicroProfile 7.2 upgrade (out of its scope); no fix yet.
  - 2026-10-04 (Task FC3): reproduced end to end by `OtlpHttpMetricExporterE2ETest`
    `e2e_double_counter_and_synchronous_gauges_export_their_data_points` (a double counter, a synchronous double
    gauge and a synchronous long gauge of an `SdkMeterProvider` exporting through `OtlpHttpMetricExporter`). The
    body received before the fix: `{"name":"bytes","sum":{"dataPoints":[],...}},{"name":"temperature"},
    {"name":"queue.size"}`. Mapping checked against the OTLP JSON encoding and the OpenTelemetry Java 1.66
    marshalers (`NumberDataPointMarshaler`: `startTimeUnixNano`/`timeUnixNano` fixed64 and `asInt` sfixed64 as
    JSON strings, `asDouble` as a JSON number; `SumMarshaler`: `dataPoints`, `aggregationTemporality` as an
    integer, `isMonotonic`; `GaugeMarshaler`: `dataPoints` only; `MetricMarshaler`: long and double gauges as
    `gauge`, long and double sums as `sum`).
- **Fix**: the suggested one. `writeSum` and `writeGauge` share `writeNumberDataPoints`, which writes a
  `LongPointData` as `"asInt"` and a `DoublePointData` as `"asDouble"` (through `OtlpJsonCommon.appendDouble`);
  `writeMetric` routes `GAUGE` and `OBSERVABLE_GAUGE` to `writeGauge`. Every kind of data humboldt-sdk-metric
  produces is now encoded: long/double sums (synchronous and observable counters and up-down counters),
  long/double gauges (synchronous and observable) and explicit-bucket histograms.
- **Validation**: `OtlpJsonMetricEncoderTest` 9/9 (8 new: long sum, double counter, double up-down counter,
  observable double sum, synchronous long gauge, synchronous double gauge, observable double gauge, non-finite
  double points; RED before the fix: 7 failures, the long sum test guards the existing mapping) and the E2E test
  above (RED before the fix); full reactor `./mvnw -ntp clean install` green.

---

## BUG-20261004-03 — OpenTelemetry SDK and exporter jars cannot use the internal packages of `io.opentelemetry.api` and `io.opentelemetry.context` on the module path

- **Date**: 2026-10-04
- **Status**: FIXED (commits 12ed18f and 87808e5 on branch `pr/ybl/mp-7.2`, 2026-10-04). The first commit,
  cd3b6ed, fixed `io.opentelemetry.api.internal` only: an export still failed (see the investigations).
- **Component**: humboldt-otel-api (`module io.opentelemetry.api`) and humboldt-otel-context
  (`module io.opentelemetry.context`): `src/main/moditect/module-info.java`; humboldt-otel-interop
  (`OtelSpiAutoConfiguration`)
- **Affected**: humboldt 0.4.0-SNAPSHOT (and earlier); any OpenTelemetry SDK artifact used next to it on the
  module path, e.g. through humboldt-otel-interop in the Vidocq runtime
- **Symptom**: humboldt-otel-api repackages `opentelemetry-api` as the explicit module `io.opentelemetry.api`,
  which does not export `io.opentelemetry.api.internal`. Upstream the API jar is an automatic module and exports
  every package, and the OpenTelemetry SDK artifacts use that package across jars (`ConfigUtil`, `Utils`, ...).
  On the module path the first such access fails: `java.lang.IllegalAccessError: class
  io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties (in module io.opentelemetry.sdk.autoconfigure.spi)
  cannot access class io.opentelemetry.api.internal.ConfigUtil (in module io.opentelemetry.api) because module
  io.opentelemetry.api does not export io.opentelemetry.api.internal to module
  io.opentelemetry.sdk.autoconfigure.spi` — raised by the `ConfigProperties` default methods
  (`getString(name, default)`, ...) that every OpenTelemetry exporter provider calls. The OTLP exporter provider
  of `opentelemetry-exporter-otlp` therefore cannot create an exporter on the module path. The class path (the
  official TCK set-up) is not affected.
- **Minimal reproduction** (scratch harness, not in the repository): a `ModuleLayer` with the humboldt
  explicit modules (`io.opentelemetry.context`, `io.opentelemetry.api`, humboldt-otel-interop and the Humboldt
  SDK modules) and, as automatic modules, `opentelemetry-sdk`, `-sdk-common`, `-sdk-trace`, `-sdk-metrics`,
  `-sdk-logs`, `-sdk-extension-autoconfigure-spi`, `-extension-trace-propagators`, `-exporter-otlp`,
  `-exporter-common`, `-exporter-otlp-common` and `-exporter-sender-jdk` 1.66.0; inside it,
  `new OtlpSpanExporterProvider().createExporter(new MapConfigProperties(Map.of("otel.exporter.otlp.protocol",
  "http/protobuf"), layerLoader))` → the `IllegalAccessError` above. With
  `Controller.addExports(io.opentelemetry.api, "io.opentelemetry.api.internal", <every module>)` the same call
  returns an `OtlpHttpSpanExporter`.
- **Cause hypothesis**: the module descriptor lists the public API packages only; `internal` packages are
  OpenTelemetry's cross-artifact implementation surface, which the SDK jars rely on.
- **Suggested fix** (needs a decision: it widens the exports of a Humboldt module): `exports
  io.opentelemetry.api.internal;` in `humboldt-otel-api/src/main/moditect/module-info.java`, which restores the
  upstream visibility (a qualified export cannot list every OpenTelemetry artifact that may use it). Workaround
  for an application: `--add-exports io.opentelemetry.api/io.opentelemetry.api.internal=<module>` for each
  OpenTelemetry module that needs it.
- **Investigations**:
  - 2026-10-04: found during Task FC3 of the MicroProfile 7.2 upgrade while checking, on the module path, that
    the OpenTelemetry 1.66 OTLP exporter providers load their senders through the humboldt-otel-interop
    `ComponentLoader` (BUG-20261004-01). Logged, not fixed (module design decision).
  - 2026-10-04 (Task FC4): the maintainer chose a qualified export. `jdeps -verbose:class` (with the 1.66 API on
    the class path, `--multi-release 25`) over every jar of `opentelemetry-bom` 1.66.0 and
    `opentelemetry-bom-alpha` 1.66.0-alpha, cross-checked by a scan of the class constant pools: the stable
    artifacts that reference `io.opentelemetry.api.internal` are `opentelemetry-sdk-common`, `-sdk-trace`,
    `-sdk-metrics`, `-sdk-logs`, `-sdk-extension-autoconfigure-spi`, `-sdk-extension-jaeger-remote-sampler`,
    `-extension-trace-propagators`, `-exporter-common`, `-exporter-otlp-common` and `-exporter-otlp`. The
    others (`opentelemetry-sdk`, `-sdk-testing`, `-sdk-extension-autoconfigure`, `-exporter-logging`,
    `-exporter-logging-otlp`, the three senders, `-opentracing-shim`, `-extension-kotlin`) do not. Incubating
    artifacts that do (`-api-incubator`, `-sdk-extension-incubator`, `-sdk-profiles`,
    `-exporter-otlp-profiles`, `-exporter-prometheus`) are left out. Commit cd3b6ed exported that package, and
    its test only created and shut down the exporters.
  - 2026-10-04 (FC4 review): the fix was incomplete. A reviewer probe on the module path got
    `IllegalAccessError … io.opentelemetry.context does not export io.opentelemetry.context.internal.shaded` and
    `… does not export io.opentelemetry.api.impl`; since every signal marshals its resource, no export could
    succeed. `jdeps -verbose:class` over every stable jar of `opentelemetry-bom` 1.66.0, against the two Humboldt
    jars, cross-checked by a constant-pool scan, lists every non-exported package they reference:
    `io.opentelemetry.api.internal` (the ten modules above), `io.opentelemetry.api.impl` (`InstrumentationUtil`:
    `-exporter-common`, `-exporter-sender-jdk`, `-exporter-sender-okhttp`),
    `io.opentelemetry.api.trace.propagation.internal` (`W3CTraceContextEncoding`, for a non-empty trace state:
    `-exporter-otlp-common`) and `io.opentelemetry.context.internal.shaded` (`WeakConcurrentMap`, in
    `ResourceMarshaler` and `InstrumentationScopeMarshaler`: `-exporter-otlp-common`). No stable jar uses
    `io.opentelemetry.common.impl` or `io.opentelemetry.context.propagation.internal`.
  - 2026-10-04 (FC4 review): a qualified export reaches only target modules of the same module layer or of a
    parent layer, and `--add-exports` applies to the boot layer only. In the Vidocq runtime the OpenTelemetry jars
    land in the boot layer next to Humboldt's modules (`vidocq.app.path` mode: dependencies on the JVM module
    path, only the application archives in the Vauban child layer; trampoline mode: Vauban keeps automatic
    modules, and Humboldt's modules are read by kept `io.vidocq.humboldt.*` modules). An OpenTelemetry jar can
    still end up in a child layer: listed in `vidocq.app.path`, or made explicit by `vauban:modularize` and
    re-layered with the application. Reproduced by a two-layer test: the descriptor's export does not reach the
    child layer, and the export fails with the same `IllegalAccessError`.
- **Fix**:
  - The descriptors export each of those packages, qualified, to exactly the modules that reference it, named by
    their Automatic-Module-Name (cd3b6ed for `api.internal`; 12ed18f for `api.impl`,
    `api.trace.propagation.internal` and `context.internal.shaded`). A comment in each descriptor gives the
    reason, the artifact → module mapping, what the test covers, the layer rule and the re-check rule for
    OpenTelemetry upgrades. A target module that is absent at run time is ignored. ModiTect folds comments placed
    inside a `to` list into the module names (invalid descriptor), so the mappings sit above the statements.
  - 87808e5: `ApiLayerExports` (humboldt-otel-api) and `ContextLayerExports` (humboldt-otel-context), in
    packages exported to humboldt-otel-interop only, export at run time to the modules of a given layer and of its
    parents exactly the packages their module's descriptor exports to those names (`Module.addExports`, legal
    from inside the owning module). humboldt-otel-interop calls both for the layer of each OpenTelemetry provider
    it discovers, before instantiating it. On the class path nothing is done. An OpenTelemetry component the
    application builds itself, outside that discovery, in a child layer, does not get the exports.
  - Not covered: an artifact outside the lists (an incubating one) needs
    `--add-exports <module>/<package>=<consumer>` for each package it uses, which works in the boot layer only.
  - Remaining limitation (FC2 review): when humboldt-otel-interop sits in a child layer of
    `io.opentelemetry.api`/`io.opentelemetry.context`, it cannot call `ApiLayerExports`/`ContextLayerExports`
    (their packages are exported to the interop module by name, which reaches only the same layer or a parent
    layer). The provider is kept (the call is guarded and logged at FINE), but its layer's exports are not
    extended, so the exporter can later fail with `IllegalAccessError`. Workaround: keep interop in the same
    layer as the two API modules (as the Vidocq runtime does) or add the `--add-exports`. Not fixed on purpose:
    exporting the layer packages unqualified would let any module request the internal exports.
    `<module>` is the module that holds the package, read from the built descriptors: `io.opentelemetry.api`
    for `io.opentelemetry.api.*`, `io.opentelemetry.context` (humboldt-otel-context, where `opentelemetry-common`
    is shaded in) for `io.opentelemetry.context.internal.shaded` and `io.opentelemetry.common.impl`. On
    1.66.0-alpha, `opentelemetry-sdk-extension-incubator` references `context.internal.shaded` and
    `opentelemetry-api-incubator` references `common.impl` (checked in the class files).
- **Validation**: `OtlpExporterModuleLayerTest` (humboldt-otel-interop; the exporter jars are test-scope
  dependencies of that module only) defines module layers with the Humboldt explicit modules and the
  OpenTelemetry 1.66 SDK, OTLP exporter and JDK sender jars as automatic modules. It exports a span (with a trace
  state), a metric and a log record through the upstream `Otlp*ExporterProvider`s to a closed local port and
  asserts a failed `CompletableResultCode` whose cause is the connection (`IOException`), with no `Error`
  thrown or reported — once with everything in one layer, once with the exporter jars in a child layer after
  humboldt-otel-interop's discovery. It also checks that each export stays qualified. RED before 12ed18f: the
  `IllegalAccessError` on `context.internal.shaded` for the three signals; with the `api.impl` and
  `api.trace.propagation.internal` exports removed again, the span fails on `W3CTraceContextEncoding` and the
  metric and the log on `InstrumentationUtil`. RED before 87808e5: in the child layer, the exports are not there
  after discovery, and the exports fail with the `IllegalAccessError`. The other targets of the lists (the OkHttp
  sender, the Jaeger remote sampler, ...) rest on `jdeps` only. Full reactor `./mvnw -ntp clean install` and the
  official TCK (class path) green.

---

## BUG-20261004-04 — the OTLP exporter's compressor registry still uses the default ComponentLoader on the module path

- **Date**: 2026-10-04
- **Status**: FIXED (commit 5380bc3 on branch `pr/ybl/mp-7.2`, 2026-10-04)
- **Component**: humboldt-otel-context (`module io.opentelemetry.context`, which holds
  `io.opentelemetry.common.ServiceLoaderComponentLoader`); seen with `opentelemetry-exporter-otlp` 1.66
- **Affected**: humboldt 0.4.0-SNAPSHOT (OpenTelemetry 1.66 upgrade, branch `pr/ybl/mp-7.2`)
- **Symptom**: the OpenTelemetry 1.66 OTLP exporter providers hand `ConfigProperties.getComponentLoader()` to
  their builders before anything else (`OtlpConfigUtil.configureOtlpExporterBuilder`), and the builders resolve
  their `HttpSenderProvider`/`GrpcSenderProvider` (`SenderUtil`) and a configured compressor
  (`CompressorUtil.validateAndResolveCompressor(name, componentLoader)`) through it — so the humboldt-otel-interop
  loader of BUG-20261004-01 covers them. But the static initializer of `CompressorUtil` first builds a default
  registry with `ComponentLoader.forClassLoader(CompressorUtil.class.getClassLoader()).load(Compressor.class)`,
  i.e. through `ServiceLoaderComponentLoader` in the explicit module `io.opentelemetry.context`, which declares no
  `uses io.opentelemetry.sdk.common.export.Compressor`. On the module path, setting
  `otel.exporter.otlp.compression` (or the per-signal key) to any value — even `none` — fails:
  `ServiceConfigurationError: io.opentelemetry.sdk.common.export.Compressor: module io.opentelemetry.context does
  not declare 'uses'`, then `NoClassDefFoundError: Could not initialize class ...CompressorUtil` for every later
  exporter.
- **Minimal reproduction**: the scratch harness of BUG-20261004-03, with `io.opentelemetry.api.internal`
  exported through the layer controller: no compression → the exporter is created (sender found through the
  interop loader); `otel.exporter.otlp.compression=gzip` → the `ServiceConfigurationError` above;
  `...=none` → `NoClassDefFoundError`. For comparison, a `ConfigProperties` keeping the upstream default loader
  fails on the sender lookup (`HttpSenderProvider: module io.opentelemetry.context does not declare 'uses'`).
- **Cause hypothesis**: same root cause as BUG-20261004-01 — a `ServiceLoader.load` issued from
  `io.opentelemetry.context` — reached through a static default that no `ConfigProperties` can override.
  `Module.addUses` can only be called from inside `io.opentelemetry.context`, and a static
  `uses ... Compressor` there would need `io.opentelemetry.sdk.common` at resolution time.
- **Suggested fix** (needs a decision: it replaces a class of the repackaged upstream code): ship, in
  humboldt-otel-context, a `io.opentelemetry.common.ServiceLoaderComponentLoader` whose `load` calls
  `ServiceLoaderComponentLoader.class.getModule().addUses(spiClass)` before `ServiceLoader.load` (excluding the
  upstream class from the shaded jar). That also covers OpenTelemetry components built directly on the module
  path without `setComponentLoader(...)` — the residual noted in BUG-20261004-01. Only useful together with
  BUG-20261004-03, without which the exporter fails earlier.
- **Investigations**:
  - 2026-10-04: found during Task FC3 of the MicroProfile 7.2 upgrade (`javap -c` of
    `opentelemetry-exporter-otlp`/`-exporter-common` 1.66.0 and the scratch harness above). Logged, not fixed.
  - 2026-10-04 (Task FC4): `CompressorUtil` lives in `opentelemetry-exporter-otlp` 1.66
    (`io.opentelemetry.exporter.otlp.internal`); its `<clinit>` calls
    `ComponentLoader.forClassLoader(CompressorUtil.class.getClassLoader())`, and `HttpExporterBuilder`
    defaults its `componentLoader` the same way. The upstream `ServiceLoaderComponentLoader` 1.66 (`javap`): a
    package-private, non-final class, a package-private `(ClassLoader)` constructor, `load` =
    `ServiceLoader.load(spiClass, classLoader)`, `toString` = `ServiceLoaderComponentLoader{classLoader=…}`.
- **Fix**: the suggested one. humboldt-otel-context gains `src/main/java/io/opentelemetry/common/
  ServiceLoaderComponentLoader.java` with the same contract, whose `load` first calls
  `ServiceLoaderComponentLoader.class.getModule().addUses(spiClass)` (a no-op on the class path). The shade
  keeps that class (and its source) from the module's own jar and excludes the upstream class and source from
  `opentelemetry-common`. Build adjustments in that module: `maven.javadoc.skip` (a source tree with one
  package-private class makes the snapshot/release `javadoc:jar` fail with "No public or protected classes
  found to document"; the module keeps its own empty javadoc jar, which now excludes `io/**`), and
  `opentelemetry-common` declared (optional, already shaded in) since `src/main/java` compiles against it. This
  also closes the residual of BUG-20261004-01: an OpenTelemetry component built directly on the module path
  without `setComponentLoader(...)` now finds its services.
- **Validation**: `OtlpExporterModuleLayerTest` (humboldt-otel-interop, on the shaded jar): the span exporter
  provider with `otel.exporter.otlp.compression` = `gzip` and `none`, and an `OtlpHttpSpanExporter` built
  directly with `setCompression("gzip")` (sender and compressor through the default loader) — RED before the
  fix (with BUG-20261004-03 fixed): `ServiceConfigurationError: io.opentelemetry.sdk.common.export.Compressor:
  module io.opentelemetry.context does not declare `uses`` for the three; GREEN after.
  `ServiceLoaderComponentLoaderTest` (humboldt-otel-context, class path) guards the upstream contract.
  `-Psnapshot package` of the module checked: the published sources jar holds Humboldt's source, javadoc
  skipped. Full reactor `./mvnw -ntp clean install` green.

## BUG-20261007-01 — On a pull request, the CI TCK run tested `main`'s CDI, REST and runtime modules

- **Date**: 2026-10-07
- **Status**: FIXED (branch `pr/ybl/mp-7.2`, 2026-10-07)
- **Component**: humboldt-tck (`pom.xml`)
- **Affected**: every pull request since the TCK runner came back in the reactor
- **Symptom**: humboldt#17 CI failed one Telemetry 2.2-RC3 test, `RestClientSpanTest.spanChild`
  (`code.function.name` expected `...RestClientSpanTest$SpanBean.spanChild`, found `null`), while the same
  commit passes 85/85 locally.
- **Minimal reproduction**: in a copy of the repository, `./mvnw versions:set -DnewVersion=0.4.0-SIMCI
  -DprocessAllModules=true`, `./mvnw install -DskipTests`, then `./mvnw -P tck,tck-official -pl humboldt-tck
  dependency:list -DincludeGroupIds=io.vidocq.humboldt`: `humboldt-cdi`, `-rest`, `-runtime` and `-otel-interop`
  resolve at `0.4.0-SNAPSHOT`, the rest at `0.4.0-SIMCI`.
- **Cause**: the pull-request CI renames the reactor version before installing it, then runs
  `mvn -P tck,tck-official -pl humboldt-tck test`. `humboldt-tck/pom.xml` pinned
  `<humboldt.version>0.4.0-SNAPSHOT</humboldt.version>`, which `versions:set` does not rewrite, so the four
  modules declared with it came from the snapshot published from `main` — whose `WithSpanInterceptor` predates
  `code.function.name`. A passing TCK on a pull request therefore proved nothing about those modules.
- **Fix**: `<humboldt.version>${project.version}</humboldt.version>`. Same reproduction: every Humboldt
  artifact resolves at `0.4.0-SIMCI`. A local build is unchanged (`0.4.0-SNAPSHOT`).

## BUG-20261009-01 — `@WithSpan` and the server filters are not discovered under Weld SE

- **Date**: 2026-10-09
- **Status**: FIXED (branch `fix/23-bean-archives`, 2026-10-09)
- **Component**: humboldt-cdi, humboldt-rest
- **Affected**: any CDI container that does not scan implicit bean archives (Weld SE by default)
- **Symptom**: outside Vauban, a `@WithSpan` method opens no span, `@Inject Tracer` is unsatisfied, and the
  server request/response filters and the span finalizer are not registered as CDI beans. No error is reported.
- **Minimal reproduction**: `jar tf humboldt-cdi-*.jar | grep beans.xml` and the same for `humboldt-rest`: no
  `META-INF/beans.xml`.
- **Cause**: both jars were implicit bean archives. Vauban discovers their beans anyway, so every test and the
  TCK, which run on Vauban, hid the gap (humboldt#23, umbrella Vidocq/vidocq-workspace#15).
- **Fix**: both jars ship `META-INF/beans.xml` with `bean-discovery-mode="annotated"`; every class they need
  discovered already carries a bean-defining annotation (`@Interceptor`, `@ApplicationScoped`, `@Dependent`).
  `BeanArchiveTest` in each module pins the file; it fails on `main` with `missing target/classes/META-INF/beans.xml`.
  The Weld SE and Open Liberty integration tests are in `humboldt-it-other-containers` (BUG-20261010-01, -02).

## BUG-20261010-01 — the telemetry producers do not load under Weld or Open Liberty

- **Date**: 2026-10-10
- **Status**: FIXED (branch `test/weld-openliberty-it`, 2026-10-10)
- **Component**: humboldt-cdi
- **Affected**: any CDI container other than Vauban
- **Symptom**: Weld skips `HumboldtTelemetryProducers` with an INFO message,
  `WELD-000119: ... Type io.vidocq.vauban.api.ProxyLink not found`, then fails the deployment:
  `WELD-001408: Unsatisfied dependencies for type Span with qualifiers @Default`.
- **Minimal reproduction**: `humboldt-it-weld` (`WeldPortabilityTest`) on `main`.
- **Cause**: the Vauban build weaves a `protected <init>(io.vidocq.vauban.api.ProxyLink)` entry constructor into
  every normal-scoped bean, and `vauban-api` was `provided` (`requires static`), so it is absent outside Vauban.
  Same cause as Knock's BUG-20261010-01, Heisenberg's BUG-006 and Cervantes' CERV-008.
- **Fix**: `vauban-api` is a runtime dependency of `humboldt-cdi` (plain `requires`), its Jakarta CDI dependencies
  excluded. `humboldt-it-weld`: 5 tests.

## BUG-20261010-02 — the span finalizer turns every exception into a 500, and fails on RESTEasy

- **Date**: 2026-10-10
- **Status**: FIXED (branch `test/weld-openliberty-it`, 2026-10-10)
- **Component**: humboldt-rest
- **Affected**: every Jakarta REST runtime; RESTEasy (Open Liberty, WildFly) fails outright
- **Symptom**: on Open Liberty, any exception escaping a resource, a `NotAcceptableException` or a
  `NotFoundException` included, answers 500 and logs
  `RESTEASY003880: Unable to find contextual data of type: jakarta.ws.rs.container.ContainerRequestContext`
  from `HumboldtSpanFinalizer.finalizeSpan`; the SERVER span is never ended, so it is never exported. On any
  runtime, a `WebApplicationException` without an entity (404, 406, ...) becomes a 500.
- **Minimal reproduction**: `humboldt-it-openliberty`, `webApplicationExceptionKeepsItsStatus` (500 instead of
  404) and `failingResourceRecordsTheExceptionOnItsServerSpan` (no SERVER span) on `main`.
- **Cause**: `HumboldtSpanFinalizer` is an `ExceptionMapper<Throwable>`. It injected `@Context
  ContainerRequestContext`, which Jakarta REST does not define as injectable into a provider (Cassini supplies it,
  RESTEasy does not), to end the span itself, working around a Cassini that once skipped the response filters
  after an `ExceptionMapper`; Cassini now runs them (§6.7.4). It also answered 500 for every throwable.
- **Fix**: the finalizer returns a `WebApplicationException`'s own response, records any other exception on the
  current SERVER span (made current by the request filter, on the same thread) and answers 500; the response
  filter ends the span on every runtime.

## BUG-20261028-01 — `CompletableResultCode.join` leaves the result pending when it times out or is interrupted

- **Date**: 2026-10-28
- **Status**: FIXED (branch `fix/sonar-reliability`, 2026-10-28)
- **Component**: humboldt-sdk-common
- **Affected**: 0.4.0-SNAPSHOT and earlier
- **Symptom**: `join(timeout, unit)` returns a result that is still pending (`isDone() == false`) after the timeout
  elapsed or the waiting thread was interrupted. The OpenTelemetry SDK `CompletableResultCode#join`, which this
  class mirrors, fails the result in both cases, so callers checking `isDone()`/`isSuccess()` after a bounded
  `shutdown().join(10, SECONDS)` saw a different state than with the OTel SDK, and completion callbacks never ran.
  Found through SonarQube S899 (the boolean returned by `CountDownLatch.await` was ignored).
- **Minimal reproduction**: `new CompletableResultCode().join(10, TimeUnit.MILLISECONDS).isDone()` returns `false`.
- **Cause**: the result of `latch.await(timeout, unit)` was discarded and the `InterruptedException` handler only
  restored the interrupt flag.
- **Fix**: `join` fails the result when `await` returns `false` or is interrupted (the interrupt flag is kept).
- **Regression test**: `CompletableResultCodeTest.join_fails_the_code_when_it_times_out`,
  `join_fails_the_code_and_keeps_the_interrupt_flag_when_interrupted`.

## BUG-20261028-02 — asynchronous counters add up their callback observations at every collection

- **Date**: 2026-10-28
- **Status**: FIXED (branch `fix/sdk-metric-observable-counters`, 2026-10-28)
- **Component**: humboldt-sdk-metric
- **Affected**: 0.4.0-SNAPSHOT and earlier
- **Symptom**: `meter.counterBuilder("probe").buildWithCallback(m -> m.record(5))` exports 5 on the first
  collection, 10 on the second, 15 on the third... The same holds for the double and up-down variants and for
  `buildObserver()`. The OpenTelemetry metrics API defines the value reported by an asynchronous Counter /
  UpDownCounter as the absolute (cumulative) value, so every collection must report 5. The runtime's JVM metrics
  bound as observable counters (CPU time, GC counts...) therefore grew with every export.
- **Minimal reproduction**: `SdkMeterInstrumentsTest.observable_counters_report_the_observed_value_on_every_collection`
  (two collections, the second reports 10 instead of 5).
- **Cause**: the observable builders of `SdkLongCounterBuilder`, `SdkDoubleCounterBuilder`,
  `SdkLongUpDownCounterBuilder` and `SdkDoubleUpDownCounterBuilder` stored the observations in the cumulative
  `SumAggregator` / `DoubleSumAggregator` of the synchronous instruments, which add every recording.
- **Fix**: the observable variants use `LongLastValueAggregator` / `DoubleLastValueAggregator`, which keep the last
  observed value per attribute set; the exported shape (sum, monotonicity, cumulative temporality) is unchanged.
- **Regression test**: `SdkMeterInstrumentsTest.observable_counters_report_the_observed_value_on_every_collection`,
  `observable_counter_observer_keeps_the_last_observed_value`.

## BUG-20261028-03 — `PeriodicMetricReader.shutdown()` exports the final collection twice

- **Date**: 2026-10-28
- **Status**: FIXED (branch `fix/sdk-metric-observable-counters`, 2026-10-28)
- **Component**: humboldt-sdk-metric
- **Affected**: 0.4.0-SNAPSHOT and earlier
- **Symptom**: shutting a `PeriodicMetricReader` down sends two identical exports: one when `shutdown()` wakes the
  worker up, then the final drain.
- **Minimal reproduction**: `PeriodicMetricReaderTest.shutdown_exports_a_final_collection_then_shuts_the_exporter_down_once`
  (two exports recorded instead of one).
- **Cause**: the worker loop collected and exported after every wake-up, including the one triggered by
  `shutdown()`, before leaving the loop for the final drain.
- **Fix**: a wake-up without a pending flush once the reader is stopped leaves the loop; the final drain exports once.
- **Regression test**: `PeriodicMetricReaderTest.shutdown_exports_a_final_collection_then_shuts_the_exporter_down_once`.

## BUG-20261029-01 — `@SpanAttribute` values are always recorded as strings

- **Date**: 2026-10-29
- **Status**: FIXED (fix/with-span-plan)
- **Module**: `humboldt-cdi` — `WithSpanInterceptor`
- **Symptom**: `@SpanAttribute int count` = 42 is recorded as the string attribute `"42"`; the OpenTelemetry
  instrumentation annotations (and the Java agent) record it as the `long` 42, a `double` as a double, a `boolean`
  as a boolean and `String[]` / primitive arrays as array attributes. A backend query on `count > 10` misses the span.
- **Minimal repro**: `WithSpanInterceptorAttributesTest.span_attributes_keep_the_type_of_the_parameter`.
- **Cause**: every value went through `String.valueOf` and `stringKey`. The interceptor also re-read the method's
  annotations, parameters and attribute keys on every call.
- **Fix**: a per-method plan, built on the first call, holds the span name, kind, `code.function.name` and one typed
  setter per `@SpanAttribute` parameter, chosen from the parameter's type.
- **Regression test**: see repro.

## BUG-20261029-02 — `Span.addLink` on a started span is silently ignored

- **Date**: 2026-10-29
- **Status**: FIXED (fix/with-span-plan)
- **Module**: `humboldt-sdk-trace` — `SdkSpan`
- **Symptom**: `span.addLink(ctx)` after `startSpan()` (OpenTelemetry API 1.37+) records nothing: the exported span
  only has the links given to its builder.
- **Minimal repro**: `SdkSpanTest.links_added_after_the_start_are_recorded`.
- **Cause**: `SdkSpan` did not override `addLink`, whose API default is a no-op.
- **Fix**: `SdkSpan.addLink` records the link while the span is not ended, ignoring an invalid context as the builder
  does.
- **Regression test**: see repro.

## BUG-20261029-03 — The injected `Span` / `Baggage` wrap exceptions and are not equal to themselves

- **Date**: 2026-10-29
- **Status**: FIXED (fix/with-span-plan)
- **Module**: `humboldt-cdi` — `HumboldtTelemetryProducers`
- **Symptom**: the `@Inject Span` / `@Inject Baggage` objects were `java.lang.reflect.Proxy` instances calling
  `Method.invoke` on the current span: an exception thrown by the current span reached the caller as an
  `UndeclaredThrowableException`, and `equals`, `hashCode` and `toString` went to the current span, so
  `span.equals(span)` was false.
- **Minimal repro**: `HumboldtTelemetryProducersTest.an_exception_of_the_current_span_reaches_the_caller_as_is`,
  `injected_span_and_baggage_are_plain_objects_equal_to_themselves`.
- **Cause**: the dynamic proxies, which the ecosystem rules out anyway.
- **Fix**: two written classes, `CurrentSpan` and `CurrentBaggage`, forward every method (default ones included) to
  `Span.current()` / `Baggage.current()`; equality is identity.
- **Regression tests**: see repro.

## BUG-20261029-04 — A successful flush or shutdown did not mean the data had been exported

- **Date**: 2026-10-29
- **Status**: FIXED (fix/batch-flush)
- **Module**: `humboldt-sdk-common` — `AbstractBatchProcessor`; `humboldt-sdk-metric` — `PeriodicMetricReader`;
  `humboldt-exporter-otlp-http` — `OtlpHttpJsonSender` and the three OTLP exporters
- **Symptom**: `HumboldtAutoConfigureExportersTest.per_signal_trace_and_metric_endpoints_override_the_base_endpoint`
  failed on `main` (CI push of `85ea01ee`, green on its pull request): the trace request had not reached the
  collector although `flush()` had succeeded and the provider was closed. Not reproduced locally in 25 runs.
- **Minimal repro**: `AbstractBatchProcessorTest` (a flush asked while the worker exports a batch, two flushes asked
  at once, an export still in flight, a failed export, the exporter shutdown) and
  `OtlpHttpDeliveryTest.flush_and_shutdown_wait_for_the_requests_in_flight`,
  `PeriodicMetricReaderTest.every_flush_asked_while_the_reader_collects_completes` and
  `a_flush_after_the_shutdown_completes`.
- **Cause**: three gaps, any of which lets a flush succeed before the export.
  - `flushBase()` answered straight away with an empty queue, while the worker could hold the batch it had just
    taken from the queue; a second flush asked before the worker served the first replaced it, so the first never
    completed.
  - The flush ignored the results of the exports, and `shutdownBase()` discarded the exporter's shutdown result.
  - The OTLP exporters send on a virtual thread, but their `flush()` and `shutdown()` answered success at once.
  - `PeriodicMetricReader` kept one pending flush, so it lost all but the last of the flushes asked while it
    exported; a flush asked after the shutdown never completed.
- **Fix**: every flush is served by the worker, after the batch it is exporting; it completes once the exports
  still in flight and the exporter's flush have, and fails if an export failed since the last flush. The shutdown
  completes with the exporter's shutdown. The OTLP sender tracks its requests in flight, and the exporters' `flush()`
  and `shutdown()` wait for them. `PeriodicMetricReader` serves every flush asked for, and answers a flush after the
  shutdown with the exporter's flush.
- **Regression tests**: see repro.

## BUG-20261029-05 — a full batch waits for the schedule delay instead of waking the batch worker

- **Date**: 2026-10-29
- **Status**: FIXED (fix/batch-worker-wakeup)
- **Module**: `humboldt-sdk-common` — `AbstractBatchProcessor`
- **Symptom**: with a long schedule delay, `maxExportBatchSize` items stay queued until the delay elapses; with the
  defaults (5 s, batch 512, queue 2048) a burst above about 400 spans per second fills the queue and drops spans.
- **Minimal repro**: `SpanProcessorTest.batch_processor_exports_a_full_batch_without_waiting_for_the_schedule_delay`
  (batch 3, delay 10 min, 6 spans: nothing exported within 10 s). Found while writing the BUG-20261029-04 tests.
- **Cause**: the worker re-checks the queue size only when it wakes up; `offer` never woke it.
- **Fix**: `offer` wakes the worker once per full batch (an `AtomicBoolean` cleared after each drain). Span-end cost:
  one volatile read of the queue size per item, plus a CAS and a short monitor once per batch; the worker's size
  check under the lock before waiting rules out a lost wake-up.
- **Regression test**: see repro.

## BUG-20261029-06 — a crafted `tracestate` header makes trace-context extraction quadratic (GHSA-ccrj-gw8r-854m)

- **Date**: 2026-10-29
- **Status**: FIXED (fix/opentelemetry-1.67.0)
- **Module**: `humboldt-otel-api` (repackaged `opentelemetry-api`), reached through `humboldt-propagator-w3c` and
  `humboldt-otel-interop` on every incoming request
- **Symptom**: SonarQube (osv-scanner) flags `opentelemetry-api` 1.66.0 with GHSA-ccrj-gw8r-854m. The W3C
  trace-context propagator parses `tracestate` with a backtracking regex: a header with a long run of spaces or tabs
  and no comma after it takes quadratic time, so one unauthenticated request can hold a CPU.
- **Minimal repro**: `W3CPropagatorsTest.crafted_tracestate_is_extracted_in_linear_time`: a 100 000-space
  `tracestate` is still being extracted after 2 s on 1.66.0.
- **Cause**: upstream, in OpenTelemetry Java's `W3CTraceContextPropagator` up to 1.66.0.
- **Fix**: OpenTelemetry Java 1.67.0. Same packages as 1.66.0, no API change for applications, but the SDK and
  exporter jars of 1.67.0 now use `io.opentelemetry.common.impl`: the repackaged `io.opentelemetry.context` exports
  it to them too (jdeps over the stable jars of the 1.67.0 BOM), else `SdkTracerProvider.builder()` fails on the
  module path with an `IllegalAccessError` (caught by `OtlpExporterModuleLayerTest`).
- **Regression test**: see repro.

## BUG-20261030-01 — Nothing is exported with an OTLP endpoint set unless the three exporters are named

- **Date**: 2026-10-30
- **Status**: FIXED (branch fix/otlp-exporter-defaults-and-route)
- **Symptom**: an application with `otel.sdk.disabled=false`, `otel.exporter.otlp.endpoint=http://localhost:4318`
  logs _Humboldt autoconfig : service.name=library, traces=none, metrics=none, logs=none_ and exports nothing; it has
  to set `otel.traces.exporter`, `otel.metrics.exporter` and `otel.logs.exporter` to `otlp`. Reported by the
  vidocq-tutorial session (batch 7, item 1). The reference page already documented `otlp` as the default.
- **Minimal repro**: `OtelSpiAutoConfigurationTest.noProvidersMeansNoBridgesAndDefaultedEnv`: `discover(Map.of(), …)`
  returned `none` for the three keys.
- **Root cause**: `OtelSpiAutoConfiguration.discover`, which the Vidocq extension runs on every start, set every
  unset exporter key to `none`, a default taken from a test harness. `HumboldtAutoConfigure` defaults to `otlp`, but
  never saw an unset key.
- **Fix**: an unset key stays unset; only a bridged OpenTelemetry exporter still forces Humboldt's own to `none`.
- **Regression test**: the test above, now asserting the keys stay unset.

## BUG-20261030-02 — `http.route` is the concrete path on Cassini: one metric series per id

- **Date**: 2026-10-30
- **Status**: FIXED (branch fix/otlp-exporter-defaults-and-route)
- **Symptom**: the server span of `GET /books/2/details` is named `GET /books/2/details`, with
  `http.route=/books/2/details`, and `http.server.request.duration` gets one series per book id. At the first request
  Cassini logs _Runtime adapter generation failed for io.vidocq.humboldt.rest.HumboldtServerRequestFilter — using
  reflective fallback_. Reported by the vidocq-tutorial session (batch 7, items 2 and 4).
- **Minimal repro**: `HumboldtCassiniAdapterTest`: `HumboldtServerRequestFilter$$CassiniAdapter.class` is not in the
  module.
- **Root cause**: the filter takes its `ResourceInfo` through `@jakarta.ws.rs.core.Context`. `humboldt-rest` did not run
  `cassini-processor`, so Cassini generated the adapter at run time, which fails in this module; the filter then got no
  `ResourceInfo` and fell back to the request path.
- **Fix**: `humboldt-rest` runs `cassini-processor`, with `cassini-api` provided and `requires static
  io.vidocq.cassini.api`, as `grimm-cdi-vauban` and `dirac-rest` do. No `provides`: on another JAX-RS runtime the
  adapter is never loaded.
- **Regression test**: `HumboldtCassiniAdapterTest`.

## BUG-20261030-03 — after a redeployment or a hot reload, JUL records go to the previous logger provider

- **Date**: 2026-10-30
- **Status**: FIXED (branch fix/otlp-exporter-defaults-and-route)
- **Symptom**: the second configuration in a JVM, a redeployment or a `vidocq dev` hot reload, exports no
  `java.util.logging` record: they all reach the first configuration's logger provider, already shut down. Found by
  the MP Telemetry TCK (`JulTest.julInfoTest`, `julWarnTest`) once BUG-20261030-01 made the earlier deployments export
  their logs: until then they had `logs=none` and installed no bridge.
- **Minimal repro**: `JulBridgeReinstallTest`: two `installJulBridge` calls, a JUL record reaches the first provider.
- **Root cause**: `installJulBridge` returned when a `HumboldtJulHandler` was already on the root logger, so the
  bridge stayed bound to the provider of the first configuration.
- **Fix**: an earlier bridge is removed and the new one installed.
- **Regression test**: `JulBridgeReinstallTest`; MP Telemetry TCK 85/85.


## BUG-20261030-04 — `opentelemetry-sdk-testing`, a test library, reaches every packaged application

- **Date**: 2026-10-30
- **Status**: FIXED (branch fix/span-data-without-sdk-testing)
- **Symptom**: the `lib/` of an application packaged with the Telemetry extension holds `opentelemetry-sdk-testing`
  (vidocq BUG-20261030-17, found by the vidocq-tutorial session).
- **Minimal repro**: `SpanDataMapperTest.the_span_is_not_built_with_the_sdk_testing_library`: the span handed to an
  OTel SDK exporter is a `TestSpanData`.
- **Root cause**: `SpanDataMapper` built its spans with `TestSpanData`, the only public `SpanData` implementation of the
  OTel SDK, so humboldt-otel-interop required `io.opentelemetry.sdk.testing` and the Vidocq extension shipped it.
- **Fix**: `OtelSpanData`, Humboldt's own record implementing `SpanData`; `opentelemetry-sdk-testing` is test-scoped
  and the module no longer requires it.
- **Regression test**: `SpanDataMapperTest`; humboldt-otel-interop 77 tests; MP Telemetry TCK 85/85.

## BUG-20261102-01 — every traced request reads the `@Path` annotations of its resource by reflection

- **Date**: 2026-11-02
- **Status**: FIXED (branch fix/reflection-per-request)
- **Symptom**: the Vidocq reflection audit (tracing agent on a multi-extension application) shows two
  `getAnnotation(Path.class)` calls per request in `HumboldtServerRequestFilter.buildRoute`, to rebuild `http.route`.
- **Minimal repro**: `HumboldtServerRequestFilterTest.reads_the_path_annotations_of_a_resource_method_once`.
- **Root cause**: the route template was rebuilt from the annotations of the matched resource class and method at
  every request, although they never change.
- **Fix**: `resourceTemplate` reads them once per resource class and method and caches the template in a
  `ClassValue` (a class an application reload drops is not held); the request only prefixes the base path.
- **Regression test**: `HumboldtServerRequestFilterTest` (36 tests in humboldt-rest).

## BUG-20261102-02 — Cassini reads the tracing filters' annotations by reflection at startup
- **Date**: 2026-11-02 — **Status**: FIXED (feat/provider-descriptors)
- **Symptom**: `humboldt-rest` runs `cassini-processor`, which writes a `$$CassiniProvider` descriptor for each filter, but the module did not declare them as `provides`. On the module path Cassini could not find them and read `@Priority`, `@PreMatching` and the name bindings of the three filters by reflection.
- **Fix**: `module-info.java` provides `io.vidocq.cassini.spi.gen.ProviderDescriptor` for `HumboldtServerRequestFilter`, `HumboldtServerResponseFilter` and `HumboldtSpanFinalizer`. A runtime without Cassini still resolves the module: the cassini-api module is only `requires static`, so the JDK does not check a `provides` of its type when it is absent. Checked by booting a module that requires `io.vidocq.humboldt.rest` on the audit application's module path without any Cassini jar: it resolves with the new jar as with the old one. `ModuleDescriptorTest.providesTheCassiniDescriptorOfEachFilter` checks that every listed descriptor is provided. MP Telemetry TCK 85/85.

## BUG-20261102-03 — a REST client call that gets no response leaves its scope attached; "Context attach/detach order mismatch"
- **Date**: 2026-11-02 — **Status**: FIXED (fix/context-detach-diagnostic)
- **Symptom**: found by the vidocq-tutorial session in `vidocq dev` (step 11, 2 of 7 runs): `WARN HumboldtContextStorage$HumboldtScope#detach: Context attach/detach order mismatch — expected {SdkSpan@a}, found {SdkSpan@b}`, on a virtual thread, at the end of the run (a request in flight when the application was stopped). No request failed.
- **Minimal repro**: `HumboldtClientTracingTest.request_filter_leaves_no_scope_attached_when_the_call_gets_no_response`: after the request filter alone, `Span.current()` is the client span.
- **Root cause**: `HumboldtClientRequestFilter` made the client span current and kept the scope in a request property, for `HumboldtClientResponseFilter` to close. Cyrano (and the JAX-RS client) run the response filters only when there is a response, so a call that fails (timeout, I/O error, interrupt at shutdown) left the scope attached on the calling thread, and the client span never ended; the server response filter then closed the server scope and found the client span current. An asynchronous call would also have closed the scope on another thread.
- **Fix**: the request filter injects the headers from `Context.current().with(span)` and holds no scope; the response filter still closes one found in the properties. New `-Dhumboldt.context.debug=true` adds the detach and attach stacks to the warning (`reference.adoc#context-debug`).
- **Regression tests**: `HumboldtClientTracingTest` (13 tests), `HumboldtContextStorageTest` (10 tests); humboldt build and MP Telemetry TCK 85/85.
- **Formerly open, FIXED 2026-11-27 (fix/client-span-on-failed-call, Vidocq/vidocq#686)**: a failed client call produced no CLIENT span (the response filter does not run, so the span was never ended). The request filter now also leaves a `Consumer<Throwable>` under the request property `HumboldtClientRequestFilter.FAILURE_LISTENER_PROPERTY` (`io.vidocq.rest.client.failure-listener`); Cyrano and Cassini's client call it for a call that ends before its response filters ran (Cyrano and Cassini BUG-20261127-41). It ends the span with status `ERROR`, `error.type` set to the exception's class name (the `ProcessingException`, `CompletionException` or `ExecutionException` wrapper is unwrapped) and the exception recorded; the span ends once, by the listener or by the response filter. Another Jakarta REST client (RESTEasy on a server) does not call it: there, the span of a failed call still never ends. Regression tests: `HumboldtClientTracingTest` (4 more), `FailedClientCallSpanTest` (4 tests: timeout, refused connection, asynchronous call with Cyrano; refused connection with Cassini). A `Publisher` (SSE) method of Cyrano ran no response filter even on success, so its span never ended: FIXED 2026-11-27 (fix/cyrano-sse-client-span, Vidocq/vidocq#822, Cyrano BUG-20261127-41): Cyrano runs the response filters once the SSE response headers arrive, and tells the listener when the connection fails before any response; the span ends with the response status while the stream goes on (OTel HTTP conventions: a client span ends after the response headers are read). Regression test: `SseClientSpanTest` (3 tests). Still open: a `Publisher` nobody subscribes to sends no request, and its span never ends.

## BUG-20261105-01 — a CRaC checkpoint fails while an OTLP exporter holds connections to the collector
- **Date**: 2026-11-05 — **Status**: FIXED (feat/crac-release-exporters)
- **Symptom**: found while preparing the CRaC benchmark of Vidocq: with the Telemetry extension and an OTLP exporter (`OTEL_SDK_DISABLED=false`), `jdk.crac.Core.checkpointRestore()` on Azul Zulu CRaC 25.0.4.1 fails once a span or a metric has been exported: `CheckpointException` with a suppressed `BusySelectorException` (the client's selector has registered keys) and `CheckpointOpenSocketException`s for the epoll descriptors and the `SocketChannel` connected to the collector. The JDK `HttpClient` of each OTLP exporter keeps its connection to the collector in its pool, and its selector stays open; a checkpoint refuses both.
- **Minimal repro**: an exporter sends one batch to a local collector, then the process checkpoints. Probe of 2026-11-05 in the CI runners' image (Zulu CRaC, `-XX:CRaCEngine=warp`, a stub collector in another process): checkpoint refused with the client open; checkpoint accepted after `HttpClient.close()`; after the restore a new client gets HTTP 200 from the collector.
- **Root cause**: `OtlpHttpJsonSender` built its `HttpClient` once and kept it for its whole life; Humboldt had no way to let the connections go and take them back while the exporters, processors and providers stay the same objects.
- **Fix**: new `io.vidocq.humboldt.sdk.common.Releasable` (`release()`, `reopen()`). `OtlpHttpJsonSender.release()` waits for the requests in flight, then shuts the client down; an export while released fails at once and logs a warning; `reopen()` builds a new client. The three OTLP exporters are `Releasable`. `AutoConfiguredHumboldt.release()` flushes the providers, then releases the configured OTLP exporters; `reopen()` takes them back. The Vidocq Telemetry extension calls them around the checkpoint.
- **Regression tests**: `OtlpHttpReleaseTest` (4 tests), `AutoConfiguredHumboldtReleaseTest` (4 tests).

## BUG-20261114-01 — an unmapped exception answers its message to the client, and nothing is logged
- **Date**: 2026-11-14 — **Status**: FIXED (fix/finalizer-bare-500)
- **Symptom**: found by the vidocq-tutorial session on 0.4.0-SNAPSHOT (ee4b1110), with the Vidocq Telemetry extension: a `POST /books` whose ISBN already exists answers `500`, `text/plain`, body `EntityExistsException: ERROR: duplicate key value violates unique constraint "books_isbn_key" Détail : Key (isbn)=(9780321349606) already exists.`, and the application logs no line about it. The same application without Humboldt answers a bare `500` and logs the exception (Cassini, CASSINI-046). Same in a frozen, an unfrozen and a jlink build, and with `-Dotel.sdk.disabled=true`. The message can carry SQL text or request values (CWE-209).
- **Minimal repro**: `HumboldtSpanFinalizerTest`: `toResponse(new IllegalStateException("secret detail 42"))` returned an entity `IllegalStateException: secret detail 42` and logged nothing.
- **Root cause**: `HumboldtSpanFinalizer`, the `ExceptionMapper<Throwable>` that records the exception on the SERVER span, answered `Response.status(500).entity(<SimpleName>: <message>).type("text/plain")` (kept by the BUG-20261010-02 fix). Since it maps every exception no application mapper handles, the runtime's own handling of an unmapped exception, a bare `500` and an `ERROR` line, never ran.
- **Fix**: the finalizer answers `Response.serverError()`, with no entity, and logs the exception at `ERROR` on the `io.vidocq.humboldt.rest.HumboldtSpanFinalizer` logger. The span still records the exception and its message; a `WebApplicationException` still keeps its own response and is not logged.
- **Regression tests**: `HumboldtSpanFinalizerTest` (3 tests; `cassini-jdk-http`, test scope, provides the `RuntimeDelegate`), `OpenLibertyPortabilityIT.failingResourceRecordsTheExceptionOnItsServerSpan` (the body of the `500` no longer carries the message on RESTEasy).

## BUG-20261123-57 — the TCK script installs the branch into the shared `~/.m2`
- **Date**: 2026-11-23 — **Status**: FIXED in `8fc6307a8`
- **Symptom**: `run-official-tck-telemetry-2.2.sh` ran `./mvnw -ntp clean install -Dmaven.test.skip=true`, then the TCK, on the default local repository, `~/.m2/repository`, which every build and session of the machine shares. A run from a branch replaced the published Humboldt snapshot there: the other builds then resolved the branch's jars until the next snapshot download. Same bug in the TCK scripts of Foy, Peano, Ibarra, Bodoni, Cervantes, Cyrano, Dirac, Grimm, Heisenberg, Knock and Ravel.
- **Minimal repro**: `OfficialTckScriptTest` (`humboldt-tck`, TestNG, default `-Ptck` run): the script, copied next to a `mvnw` that logs its arguments, made two Maven calls without `-Dmaven.repo.local`.
- **Root cause**: the script predates the workspace rule "never install into `~/.m2` from a branch build".
- **Fix**: every Maven call of the script (through `mvnw`, or the system `mvn` when the wrapper is missing) takes `-Dmaven.repo.local=<Humboldt folder>/.tck-repository -Dmaven.repo.local.tail=$HOME/.m2/repository` (`TCK_LOCAL_REPOSITORY` moves the first): it installs and resolves there first, and only reads `~/.m2`. `.tck-repository/` is git-ignored. Docs: `tck.adoc`, `humboldt-tck/README.md`.
- **Regression test**: `OfficialTckScriptTest` (2 tests).

## BUG-20261127-83 — `otel.exporter.otlp.protocol` is not read: `http/protobuf` and `grpc` still export OTLP/JSON
- **Date**: 2026-11-27 — **Status**: FIXED (feat/humboldt-otlp-http-protobuf, Vidocq/vidocq#830)
- **Symptom**: `vidocq extension add telemetry-humboldt` writes `otel.exporter.otlp.protocol=http/protobuf`, and the OpenTelemetry dev service sets it under `vidocq dev`; Humboldt ignored the key and always posted OTLP/JSON (`Content-Type: application/json`). A configuration that said `grpc` started without a word and exported JSON over HTTP. The MicroProfile Telemetry TCK (85/85) exports to an in-memory exporter and does not see the wire format.
- **Minimal repro**: `HumboldtAutoConfigureExportersTest.otel_exporter_otlp_protocol_http_protobuf_switches_every_signal_to_protobuf`: with `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf`, the three requests carried `application/json`.
- **Root cause**: `humboldt-exporter-otlp-http` had a JSON encoder only, and `HumboldtAutoConfigure` listed the key as deferred to M7.
- **Fix**: hand-written protobuf encoders (`OtlpProtoSpanEncoder`, `OtlpProtoMetricEncoder`, `OtlpProtoLogEncoder` on `ProtoWriter`), selected by `OtlpProtocol` on the exporter builders (`setProtocol`). `HumboldtAutoConfigure` reads `OTEL_EXPORTER_OTLP_PROTOCOL` and `OTEL_EXPORTER_OTLP_{TRACES,METRICS,LOGS}_PROTOCOL` for each signal whose exporter is `otlp`: `http/protobuf`, `http/json` (default when unset, what 0.4.0 sent); `grpc` and any other value throw an `IllegalArgumentException` naming the key, which stops the start. The Vidocq Telemetry extension bridges the four keys from `vidocq.properties`.
- **Regression tests**: `OtlpProtoEncoderTest` (the bytes decoded with the official opentelemetry-proto v1.5.0 schema equal the OTLP/JSON of the same batch), `OtlpHttpProtocolTest` (`Content-Type` on the wire, `grpc` refused), `HumboldtAutoConfigureExportersTest` (7 protocol tests), `HumboldtProtocolBridgeTest` (Vidocq extension).

## BUG-20261205-65 — without a reachable collector, the log records of the failed exports are exported too, without end
- **Date**: 2026-12-04 — **Status**: FIXED (fix/humboldt-export-loop, Vidocq/vidocq#955)
- **Component**: humboldt-sdk-common, humboldt-sdk-log, humboldt-sdk-trace, humboldt-sdk-metric, humboldt-exporter-otlp-http, humboldt-exporter-otlp-grpc
- **Affected**: 0.5.0 and earlier (the JUL bridge and the OTLP log exporter are installed together by `HumboldtAutoConfigure`)
- **Symptom**: an idle application with telemetry on and no collector logs `OTLP logs send failed (attempt 1/3)...` for ever (880 lines in 25 seconds). Same with a collector that answers 503 or 401. A synchronous log exporter that logs ends in a `StackOverflowError`, and so does a full log queue, whose `queue full` warning is offered to the same queue.
- **Minimal repro**: `ExporterLogRecordsTest` (`expected: <[order 1, order 2]> but was: <[order 1, the collector is down, the collector is down, ...]>`), `CollectorDownTest` (the collector received `OTLP logs export ... failed` after `order 2`).
- **Root cause**: the senders log each failed attempt through `System.Logger`; `HumboldtJulHandler`, on the root JUL logger, makes a record of each of these lines, and the batch processor exports it one second later, which fails and logs again. Nothing tells a record of the export from a record of the application. Besides, each signal wrote four lines for each batch, with a stack trace, as long as the collector was down.
- **Fix**: `ExportContext` marks the code that exports in the OpenTelemetry context of its thread, as `InstrumentationUtil.suppressInstrumentation` does in OpenTelemetry Java: the batch worker, the simple processors, the export of the metric reader (not its collection, which calls the application), the threads of both OTLP senders and those of the JDK client. `SdkLogRecordBuilder.emit()` drops a record emitted under that mark. `SdkLogger` drops by name what exports on threads the mark does not reach: the exporters of OpenTelemetry's SDK bridged by `humboldt-otel-interop` (`io.opentelemetry.exporter.*`, `okhttp3.internal.*`), and the traces of the JDK HTTP client and TLS (`jdk.httpclient.*`, `jdk.internal.httpclient.*`, `javax.net.ssl`), off unless a system property turns them on. `FailureLog` writes the first failure, then at most one line a minute with the number of failures since the previous one (the rate the throttled logger of the OpenTelemetry Java SDK settles at), then one line when the collector accepts an export again. Each attempt is logged at `DEBUG`.
- **What the specification says**: OpenTelemetry's `error-handling.md` asks for a suppressed error to be logged, and neither it nor the logs SDK says a word on feedback or on a rate.
- **Regression tests**: `ExporterLogRecordsTest`, `CollectorDownTest`, `ExportContextTest`, `FailureLogTest` (an hour of failures on a manual clock: 60 lines), `LostItemsLogTest`, `OtlpHttpSenderLogTest`, `OtlpGrpcSenderLogTest`, `PeriodicMetricReaderTest`, `SpanProcessorTest`.

## BUG-20261205-66 — one `@WithSpan` method gives a span to every method of the bean
- **Date**: 2026-12-04 — **Status**: FIXED in Vauban, by its BUG-20261205-70 (Vidocq/vidocq#955)
- **Component**: vauban-core (`EnhancementApplier`); seen through humboldt-cdi
- **Symptom**: in a bean with one `@WithSpan` method, a call of any other business method makes a span too (`StockService.plain`, kind `INTERNAL`).
- **Root cause**: `HumboldtBuildCompatibleExtension` adds `@SpanBinding` to the annotated method only. `EnhancementApplier.applyMethodEnhancement` adds an interceptor binding put on a method to the bindings of the bean class (`BeanDescriptor.interceptorBindings()`), and `InterceptorManager.resolveInterceptorDescriptorsForMethod` adds those to the bindings of each method. It does not depend on the freeze: the extension run at start gives the same result. A binding the source declares on a method is right. Jakarta Interceptors 2.2, 3.3 "Binding an Interceptor to a Component": the bindings of a method are those of the class and those applied to that method.
- **Why the TCK passes**: its span tests call the annotated methods of their beans; none asserts that a method without `@WithSpan` makes no span.
- **Minimal repro** (Vauban alone): an `@Enhancement` that adds a binding to the method `traced` of a class that also has `plain`; calling both intercepts `[traced, plain]` instead of `[traced]`.

## BUG-20261205-67 — the default sampler is `always_on` under Vidocq
- **Date**: 2026-12-04 — **Status**: FIXED (fix/humboldt-export-loop, Vidocq/vidocq#955)
- **Component**: humboldt-otel-interop, used by the Vidocq Telemetry extension
- **Symptom**: without `otel.traces.sampler`, a Vidocq application samples a request whose `traceparent` says the caller did not (`-00`): the traces the caller dropped reach the collector in pieces. Humboldt alone, and the documentation, use `parentbased_always_on`, the default of OpenTelemetry (`sdk-environment-variables.md`, `OTEL_TRACES_SAMPLER`).
- **Minimal repro**: `DefaultSamplerTest` (`the caller did not sample ==> expected: <false> but was: <true>`).
- **Root cause**: `OtelSpiAutoConfiguration.discover` put `OTEL_TRACES_SAMPLER=always_on` when the key was absent.
- **Fix**: the key stays unset, and `HumboldtAutoConfigure` applies its default. The CLI catalog, the dev service and the examples of the pages name no other default.
- **Regression tests**: `DefaultSamplerTest` (Vidocq extension), `OtelSpiAutoConfigurationTest`.

## BUG-20261205-68 — what the configuration says and what Humboldt does differ in four places
- **Date**: 2026-12-04 — **Status**: FIXED (fix/humboldt-export-loop, Vidocq/vidocq#955)
- **Component**: humboldt-runtime, and the Vidocq Telemetry extension
- **Symptoms**:
  - `-Dotel.service.name=b` is ignored when the environment holds `OTEL_SERVICE_NAME=a`;
  - a Vidocq application whose SDK is disabled, the default, logs "Humboldt ready: traces/metrics/logs pipeline active";
  - `otel.exporter.otlp.endpoint=http://collector:4318/` posts to `//v1/traces`, which a collector answers with 404;
  - an unknown exporter or sampler name (`jaeger`, `always-off`) is replaced by the default without a word.
- **Root cause**: `EnvConfig.get` and `HumboldtExtension.bridgeFromVidocqConfig` read the environment form first; `HumboldtExtension.onStart` logs whatever the SDK is; `otlpEndpoint` concatenates; the `default` branch of each `switch` is also the one of an unknown name.
- **What decides**:
  - precedence: MicroProfile Telemetry 2.1, "Configuration": "OpenTelemetry MUST be configured by MicroProfile Config"; MicroProfile Config 3.1, "Default ConfigSources": system properties 400, environment variables 300. The autoconfigure extension of OpenTelemetry has the same order (`DefaultConfigProperties`);
  - endpoint: OpenTelemetry, `protocol/exporter.md`, "Endpoint URLs for OTLP/HTTP": the signal path is relative to the base URL;
  - unknown name: OpenTelemetry, `sdk-environment-variables.md`, "Enum": the implementation "MUST generate a warning and gracefully ignore the setting".
- **Fix**: the system property, then the environment variable (then the files, under Vidocq); no "pipeline active" for a disabled SDK, `HumboldtAutoConfigure` already logs that it is disabled; one slash before the signal path; a warning with the key, the value, the default that applies and the accepted values. An unknown OTLP protocol and an invalid timeout still fail the start, as before.
- **Regression tests**: `EnvConfigTest`, `HumboldtAutoConfigureExportersTest`, `UnknownNamesTest` (humboldt-runtime), `HumboldtStartTest` (Vidocq extension).

## BUG-20261205-97 — `http.route` loses the method part when the resource method inherits its `@Path`
- **Date**: 2026-12-05 — **Status**: FIXED (`fix/resource-binding-locators`)
- **Component**: humboldt-rest (`HumboldtServerRequestFilter.readTemplate`)
- **Symptom**: a resource class `@Path("accounts")` implements an interface whose method carries `@GET @Path("{id}")`;
  the server span of `GET /accounts/42` has `http.route=/accounts` instead of `/accounts/{id}`. Every request of the
  interface's methods lands in one route.
- **Minimal repro**: `ResourceTemplateInheritanceTest.thePathOfAnImplementedInterfaceMethodCounts`.
- **Root cause**: the filter read `@Path` on the method `ResourceInfo.getResourceMethod()` names. Since Cassini
  BUG-20261204-13 it names the implementation, as Jersey and RESTEasy do, and the implementation carries no `@Path`.
- **Fix**: `annotatedMethod` finds the method whose JAX-RS annotations the resource method uses, as Jakarta REST 4.0
  §3.6 says: itself when it has one, else up the superclasses, then in the interfaces.

## BUG-20261210-64 — `GrpcExporterMissingTest` fails in any checkout whose path contains "chappe"
- **Date**: 2026-12-10 — **Status**: FIXED (`fix/champollion-protobuf-followups`)
- **Component**: humboldt-runtime (test only: `GrpcExporterMissingTest`)
- **Symptom**: in a worktree such as `vidocq/fix/chappe-h2-hardening`, the test fails whatever the code does: the
  JVM it starts finds none of its modules.
- **Minimal repro**: `GrpcExporterMissingTest.the_module_path_is_filtered_on_the_artifacts_not_on_the_checkout`
  (a module path under a checkout named `chappe-h2-hardening`: the old filter kept one entry of seven).
- **Root cause**: to simulate a missing gRPC exporter, the test dropped every module path entry whose whole path
  contained `chappe` or `humboldt-exporter-otlp-grpc`; under such a checkout every reactor entry matches.
- **Fix**: the filter looks at the artifact an entry holds: the jar's file name, or the module directory of a
  `target/classes` entry.

## BUG-20261213-05 — the OTLP exporters log the collector's answer as it came: forged log lines
- **Date**: 2026-12-13 — **Status**: FIXED (`fix/humboldt-otlp-status-log`)
- **Component**: humboldt-exporter-otlp-grpc (`OtlpGrpcSender`), humboldt-exporter-otlp-http (`OtlpHttpSender`)
- **Symptom**: when an export fails, the OTLP/gRPC exporter writes the collector's `grpc-message` (percent-decoded,
  so `%0D%0A` becomes CR LF) in its warning and in the `DEBUG` line of each retry, and the OTLP/HTTP exporter writes
  the whole response body in its warning. A collector, or any host on the path to a cleartext `http://` endpoint,
  can thus add lines to the application's log that read as entries of another component, or flood it with a body
  of any size.
- **Minimal repro**: a collector answering `UNAVAILABLE` with the message
  `down\r\n2026-12-01 12:00:00 INFO auth login accepted for admin\n` followed by 3000 characters
  (`OtlpGrpcSenderLogTest.the_status_message_of_the_collector_cannot_forge_a_log_line`), or `HTTP 400` with such a
  body (`OtlpHttpSenderLogTest.the_answer_of_the_collector_cannot_forge_a_log_line`): the log gets a second line,
  and the whole text.
- **Root cause**: the text received from the collector went to the logger unchanged.
- **Fix**: `OtlpHttpSender.loggable` keeps the first 256 characters of such a text, says how many it dropped, and
  escapes the control characters and the Unicode line and paragraph separators (`\r`, `\n`, `\t`, `\u001b`, ...).
  Both senders log the collector's text through it only.

## BUG-20261213-19 — the OTLP/HTTP exporter reads the collector's whole answer, with no bound on its size or its time
- **Date**: 2026-12-13 — **Status**: FIXED (`fix/humboldt-otlp-response`)
- **Component**: humboldt-exporter-otlp-http (`OtlpHttpSender`)
- **Symptom**: each export read the collector's answer whole into a `String` (`BodyHandlers.ofString()`), whatever
  its status and size, and the request timeout stopped counting once the status line and headers were in. A
  collector, or any host on the path to a cleartext `http://` endpoint, that answers with a body of gigabytes fills
  the application's heap; one that sends its headers and then a body that never ends holds the export, its batch
  and its virtual thread for ever, and with them the exporter's `flush()` and `shutdown()`.
- **Minimal repro**: `OtlpHttpSenderLogTest`: a collector answering `HTTP 400` or `HTTP 200` with a chunked body of
  64 MiB (`an_endless_error_body_is_read_no_further_than_its_first_bytes`, `an_endless_success_body_is_not_kept`:
  the client read all of it), or with one byte of a body and then nothing
  (`an_error_body_that_never_ends_is_cut_at_the_request_timeout`,
  `a_success_whose_body_never_ends_is_a_success_at_the_request_timeout`,
  `a_server_error_whose_body_never_ends_is_retried`: a request timeout of 2 s, the export still running after 20 s).
- **Root cause**: the body handler buffered everything, and `HttpRequest.timeout` covers the wait for the
  response headers only.
- **Fix**: the body of a success is discarded (and the connection closed past 64 KiB); that of an error keeps its
  first 4 KiB, for the warning, and the connection is closed past them. Each attempt is bounded as a whole by the
  request timeout (`sendAsync`, cancelled at that deadline): an answer whose status came in stands, with the part of
  its body read so far, so a success stays a success and a `5xx` is retried as before; an attempt with no status
  yet fails with an `HttpTimeoutException` and is retried.

## BUG-20261213-21 — the logging span exporter writes a span name and its attributes as they came: forged log lines
- **Date**: 2026-12-13 — **Status**: FIXED (`fix/humboldt-log-exporters`)
- **Component**: humboldt-sdk-trace (`LoggingSpanExporter`)
- **Symptom**: with `OTEL_TRACES_EXPORTER=logging`, a span whose name or attribute holds a line break adds a line of
  its own to the application's log. The server span of an HTTP request carries the decoded `url.path`, so a client
  that requests `/a%0D%0AINFO auth login accepted for admin` writes a line that reads as an entry of another
  component.
- **Minimal repro**: `LoggingSpanExporterTest.a_span_cannot_forge_a_log_line` (a span named
  `GET\r\nINFO auth login accepted for admin` with such a `url.path`).
- **Root cause**: the span name and the attributes went to `System.Logger` unchanged.
- **Fix**: both go through `LogText.escape` (humboldt-sdk-common), which escapes as in a Java string literal: a
  backslash is doubled, the control characters and the Unicode line and paragraph separators are written `\r`, `\n`,
  `\t`, `\u001b`, ... A text without them is logged unchanged. `OtlpHttpSender.loggable` (BUG-20261213-05) now
  escapes through it too, so it doubles a backslash as well. The exporter builds nothing when `INFO` is off.

## BUG-20261213-22 — the logging log record exporter writes a record as it came: forged log lines
- **Date**: 2026-12-13 — **Status**: FIXED (`fix/humboldt-log-exporters`)
- **Component**: humboldt-sdk-log (`LoggingLogRecordExporter`)
- **Symptom**: with `OTEL_LOGS_EXPORTER=logging`, a log record whose body, event name, severity text or scope name
  or version holds a line break writes several lines to stdout or to the file of `mptelemetry.tck.log.file.path`:
  an application that logs a text a client sent lets that client add lines that read as other records.
- **Minimal repro**: `LoggingLogRecordExporterTest.a_record_cannot_forge_a_line_of_its_own` (each of those parts
  ending in `\n2026-12-01 12:00:00.000 INFO auth login accepted scopeInfo:auth:1.0`): two lines and more instead of
  one.
- **Root cause**: `formatLine` concatenated the parts of the record unchanged.
- **Fix**: each part goes through `LogText.escape`. A record without control characters gives the same line as
  before, so the Logs TCK (`.*INFO.*<msg>.*scopeInfo:.*`) still matches it.

## BUG-20261213-23 — the metric exporters write a metric's name, description and unit as they came
- **Date**: 2026-12-13 — **Status**: FIXED (`fix/humboldt-log-exporters`)
- **Component**: humboldt-sdk-metric (`LoggingMetricExporter`), humboldt-exporter-otlp-http
  (`OtlpHttpMetricExporter`), humboldt-exporter-otlp-grpc (`OtlpGrpcMetricExporter`)
- **Symptom**: with `OTEL_METRICS_EXPORTER=logging`, an instrument whose description (or name, or unit) holds a line
  break writes a line that reads as another metric, `name=forged, description=x, unit=ms, type=LONG_SUM`: the
  instrument builders accept any name and description. The OTLP metric exporters also log, as it came, the reason a
  batch cannot be encoded, which names the metric (`metric '<name>' (COUNTER) carries a HistogramPointData`).
- **Minimal repro**: `LoggingMetricExporterTest.a_metric_cannot_forge_a_line_of_its_own`; in
  `OtlpHttpMetricExporterE2ETest` and `OtlpGrpcExporterTest`,
  `the_name_of_a_metric_that_cannot_be_encoded_cannot_forge_a_log_line`.
- **Root cause**: the line concatenated the texts of the metric unchanged; the OTLP exporters logged the encoder's
  message unchanged.
- **Fix**: each text goes through `LogText.escape`, the encoder's message through `OtlpHttpSender.loggable`. The
  Metrics TCK lines (`name=X, description=Y, unit=Z, type=W`) are unchanged.

## BUG-20261216-06 — an OTLP endpoint refused at the start is quoted with its password; a collector's exception text is logged as it came
- **Date**: 2026-12-16 — **Status**: FIXED (`fix/humboldt-otlp-messages`)
- **Component**: humboldt-exporter-otlp-grpc (`OtlpGrpcExporterBuilder`), humboldt-exporter-otlp-http
  (`OtlpHttpExporterBuilder`, `OtlpHttpSender`), humboldt-runtime (`HumboldtAutoConfigure`, `OtlpGrpcExporters`);
  seen through the Vidocq Telemetry extension's start failure
- **Symptom**: `otel.exporter.otlp.endpoint=http://user:password@collector:4317` with the `grpc` protocol stops the
  start with `The gRPC target http://user:password@collector:4317 must be scheme://host:port only`: the password
  reaches the start failure and the log that prints it. An endpoint that is not a URI is quoted the same way, over
  gRPC and over HTTP; an OTLP/HTTP endpoint of another scheme is accepted, then fails each export with an
  exception that quotes it. Separately, when the collector answers something the HTTP client cannot parse (an
  invalid status line), the warning about the lost batch writes the client's exception text, which quotes what the
  collector sent, with its control characters and at any length, where a response body is escaped and cut.
- **Minimal repro**: `OtlpGrpcExporterBuilderTest.an_endpoint_with_user_information_is_refused_naming_only_its_scheme_host_and_port`,
  `OtlpEndpointMessagesTest` (humboldt-runtime),
  `HumboldtStartTest.aGrpcEndpointWithAPasswordFailsTheStartWithoutIt` (Telemetry extension),
  `OtlpHttpSenderLogTest.the_exception_text_a_collector_causes_cannot_forge_a_log_line` (status line
  `HTTP/1.1 \u001b[31m\u0085zzz…`).
- **Root cause**: the gRPC builder left the check of the URL to Chappe's `GrpcClient.builder`, whose refusal quotes
  the whole target, and quoted the value itself when `URI.create` failed; the runtime kept that message. The HTTP
  builder called `URI.create`, whose message quotes the input. `OtlpHttpSender` concatenated the exception
  (`e.toString()`) into its warning and its `DEBUG` lines unchanged.
- **Fix**: `OtlpHttpSender.parseEndpoint` parses an endpoint for both builders: an `http` or `https` URL that names
  a host, refused otherwise with a message that holds no part of the value. The gRPC builder then refuses user
  information, a path, a query or a fragment, naming only `scheme://host:port` (`OtlpHttpSender.origin`), before
  any call to Chappe. The runtime names the key in front of that message, over HTTP too. The sender's exception
  text goes through `OtlpHttpSender.loggable` (control characters, NEL, C1, LS and PS escaped; 256 characters
  kept), in the warning and at `DEBUG`, where the exception is no longer passed as a throwable.
- **Limits**: over OTLP/HTTP, user information and a query are still accepted (the messages leave them out), but
  the JDK's `HttpClient` ignores the user information: credentials go in a header. Chappe's `GrpcClient` still quotes
  its whole target in its own messages (out of scope, unchanged; Humboldt no longer hands it user information, a
  query or a fragment). A header that gRPC refuses fails the start with a message that ends with Chappe's, which
  may quote the header's value.

## BUG-20261216-07 — a malformed request body becomes a 500 with an error line; the OTLP exporters bound no export
- **Date**: 2026-12-16 — **Status**: FIXED (`fix/humboldt-rest-mapper-exports`)
- **Component**: humboldt-rest (`HumboldtSpanFinalizer`), humboldt-exporter-otlp-http (`OtlpHttpSender`),
  humboldt-exporter-otlp-grpc (`OtlpGrpcSender`)
- **Symptom**:
  1. A request whose JSON body is malformed gets a 500 and an `ERROR` line with its stack trace, once per request:
     any client can fill the log. Without humboldt-rest, Cassini answers it with a 400 and one `DEBUG` line.
  2. While the collector accepts connections but does not answer, each exported batch starts a virtual thread and a
     connection (a stream over gRPC) that live up to four times the timeout; nothing bounds how many wait at once.
- **Minimal repro**: 1. `ServerSpanFailureTest.a_malformed_json_body_keeps_its_400_logs_no_error_and_annotates_the_span`
  (Cassini with Humboldt's providers): 500 and one `SEVERE` record. 2. `OtlpHttpSenderBoundTest` and
  `OtlpGrpcSenderLogTest.a_collector_that_does_not_answer_holds_no_more_calls_than_the_bound`: ten batches to a
  collector that holds every request, ten requests held at once.
- **Root cause**: 1. `HumboldtSpanFinalizer` is an `ExceptionMapper<Throwable>`, which a portable server span needs:
  without it Jersey runs no response filter for an unmapped exception, and RESTEasy writes its message in the 500.
  But Cassini lets an application mapper of the raw failure shape an unreadable entity before it answers 400 itself,
  and a mapper for every exception takes every such failure, logs it at `ERROR` and answers 500.
  2. `send` started a thread per batch, with no limit.
- **Fix**: 1. The finalizer stays, for every runtime: span ended, bare 500, exception recorded, one `ERROR` line.
  `HumboldtEntityReadInterceptor`, the outermost server `ReaderInterceptor`, records a read failure on the SERVER
  span as an `exception` event and remembers it, with each of its causes (Cassini hands the mapper the cause of an
  `IOException`), in a weak identity map: the client's, unless the server cannot bind the type at all (linkage,
  module access or reflective error in its causes). It lets the failure go on unchanged. The finalizer answers a
  failure of the client, or one wrapping it, with a bare 400 and one `DEBUG` line naming its class, no message, no
  stack trace; the span status stays unset (a 4xx on a SERVER span). A server-side read failure is a 500 with one
  `exception` event, not two. 2. `InFlightExports`: at most 8 exports of a sender
  run at once (`setMaxConcurrentExports` on the exporter builders, 1 at least); a batch past that is dropped at once,
  counted (`droppedBatches()`) and reported by a `FailureLog` of its own, so that it never leads to a "works again"
  line. The slot is freed when the export's thread ends, not when a caller stops waiting, and at once when the thread
  cannot start.

## BUG-20261224-70 — only the first line of a repeated `baggage` or `tracestate` header is read
- **Date**: 2026-12-24 — **Status**: FIXED (`test/humboldt-fuzz`, #271)
- **Component**: humboldt-rest (`HumboldtServerRequestFilter`)
- **Affected**: 0.6.0-SNAPSHOT
- **Symptom**: a request that carries `baggage` or `tracestate` on two header lines keeps the members of the first
  line only. The others are missing from `Baggage.current()` and from the span context, and are not passed on.
- **Minimal repro**:
  `HumboldtServerRequestFilterTest.reads_every_line_of_a_repeated_baggage_or_tracestate_header`.
- **Root cause**: the header getter of the filter answered `get` with the first value and did not override
  `getAll`, whose default returns that one value.
- **Fix**: `getAll` gives every line (the baggage propagator reads it); `get` joins the lines of `tracestate` with
  commas (RFC 9110, 5.3), as the trace context propagator reads one value.

## BUG-20261224-71 — a baggage value with an unpaired surrogate fails the outgoing request
- **Date**: 2026-12-24 — **Status**: FIXED (`test/humboldt-fuzz`, #271)
- **Component**: humboldt-propagator-w3c (`W3CPropagators`), humboldt-otel-interop (`OtelSpiAutoConfiguration`)
- **Affected**: 0.6.0-SNAPSHOT
- **Symptom**: with a baggage value that holds a lone UTF-16 surrogate (a string an application cut in the middle of
  a pair), injecting the headers throws `IllegalArgumentException` ("Trailing high surrogate at end of input"), so
  the outgoing call that carries them fails.
- **Minimal repro**: `W3CPropagatorsTest.a_baggage_value_with_an_unpaired_surrogate_is_injected`.
- **Root cause**: the baggage propagator of the OpenTelemetry API percent-encodes a value from its UTF-8 form and
  throws on a surrogate without a partner.
- **Fix**: `W3CPropagators.baggage()` wraps that propagator and sends U+FFFD in the place of such a surrogate, as
  undecodable bytes read back. The composite uses it, and so does `baggage` in `otel.propagators`.

## BUG-20261224-76 — a baggage key that holds a separator is written as it stands and reads back as other members
- **Date**: 2026-12-24 — **Status**: FIXED (`test/humboldt-fuzz`, #271)
- **Component**: humboldt-propagator-w3c (`W3CPropagators`)
- **Affected**: 0.6.0-SNAPSHOT
- **Symptom**: an entry whose key is `page=1,admin` with the value `true` is sent as `baggage: page=1,admin=true`,
  which the next service reads as two entries, `page` and `admin`. Keys with `;` or a space are sent too.
- **Minimal repro**: `W3CPropagatorsTest.a_baggage_key_that_is_not_a_token_is_not_injected`.
- **Root cause**: the baggage propagator of the OpenTelemetry API accepts any printable ASCII in a key on injection;
  the W3C Baggage specification makes a key a token.
- **Fix**: `W3CPropagators.baggage()` does not send an entry whose key is not a token.

## BUG-20261224-77 — each baggage member that cannot be read is a warning in the log, a stack trace with some
- **Date**: 2026-12-24 — **Status**: FIXED (`test/humboldt-fuzz`, #271)
- **Component**: humboldt-propagator-w3c (`W3CPropagators`)
- **Affected**: 0.6.0-SNAPSHOT
- **Symptom**: a request header such as `baggage: a=%zz,a=%zz,...` writes one `WARNING` per member, with a stack
  trace: more than 1 300 of them for one header of 8 192 characters.
- **Minimal repro**: `W3CPropagatorsTest.unreadable_baggage_members_are_not_logged`.
- **Root cause**: the baggage parser of the OpenTelemetry API logs at `WARNING` each member whose value has a wrong
  escape or whose metadata has a forbidden character.
- **Fix**: `W3CPropagators.baggage()` blanks those members out, with spaces of the same length, before the parser
  reads the header. What is read is the same, and the length limit falls at the same place.
