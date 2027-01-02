# BUG — Cyrano

Tracking of reproducible bugs in `cyrano` (internal issues, regressions, incorrect behaviours
not yet fixed). Vidocq workspace convention: short id, date, symptom,
minimal repro, root cause hypothesis, status.

---

## BUG-20270102-41 — A followed redirection carried the headers the client propagated, to any host, with no way to narrow it

- **Opened**: 2027-01-02
- **Status**: FIXED (fix/cyrano-redirects-followed-by-cyrano)
## BUG-20270102-43 — A client had no default wait for the headers or the body of an answer

- **Opened**: 2027-01-02
- **Status**: FIXED (fix/cyrano-default-timeouts)
- **Module**: `cyrano-core`

### Symptom

With `followRedirects`, the HTTP client of the JDK followed a redirection to any host. The headers of the inbound
request that the client propagated (`@RegisterClientHeaders`, `propagateHeaders`) went to the new host too, and a
service could lead the client to any address of the machine's network: there was no setting to keep redirections
within the origin of the call or away from loopback, link-local and private addresses. (The JDK already left out
`Authorization` and `Cookie` for another origin.)

### Minimal repro

`CyranoRedirectsTest.theHeadersTheInboundRequestPropagatedAreDroppedAcrossOriginsToo`, `fiveRedirectionsAreFollowed`
(the JDK stopped after five and returned the `302`, which the call mapped as its result),
`sameOriginOnlyRefusesARedirectionToAnotherOrigin`, `refusePrivateAddressesRefusesARedirectionToALoopbackAddress`,
`aPostMovedWith302IsRepeatedAsAGetWithoutItsBody`: red before the fix.

### Cause

The redirections were followed inside `HttpClient.send`, with `HttpClient.Redirect.NORMAL`: Cyrano ran its request
filters and computed the headers once, before that, and could neither tell which headers came from the inbound request
nor look at the address of a hop.

### Fix

The JDK client uses `Redirect.NEVER`; `CyranoRedirects` follows them, for a synchronous, an asynchronous and an event
stream call: at most five hops (a sixth fails the call with an `IOException`); `Authorization`, `Cookie`,
`Proxy-Authorization` and the propagated headers are kept only within the origin (scheme, host, port); `https` to
`http` stays refused (the redirection is the answer); a `301`/`302` of a `POST` and a `303` become a `GET` without a
body. Two client properties, `io.vidocq.cyrano.redirects.same-origin-only` and
`io.vidocq.cyrano.redirects.refuse-private-addresses`, refuse a redirection to another origin, or to an address that is
loopback, link-local, private or unspecified. `followRedirects` stays off by default. Behaviour changes: a chain longer
than five fails the call (the `302` was returned before), and each hop starts the read timeout again (the whole chain
shared one; `io.vidocq.cyrano.call-timeout`, BUG-20270102-43, bounds the whole chain). The host of the second property is resolved for the check and again by the connection: a name whose
address changes between the two is not covered (documented).
A client built without `readTimeout` set no bound on the wait for the response headers or on the silence of the body: a
server that accepted the connection and said nothing held the call, and the request of the caller, for ever. There was
no bound on the length of a whole call either, and no way to give the headers and the body different waits.

### Minimal repro

`CyranoTimeoutsEndToEndTest` (a server that sends no headers, a body that stops, a body that keeps coming past a call
timeout) and `CyranoClientTimeoutsTest` (the waits, their defaults and settings, with a clock the test moves): red
before the fix (the calls never returned).

### Cause

The only wait was `readTimeout`, off by default, one value for the headers and the body.

### Fix

Defaults of 30 s for the headers (counted from the sending of the request) and 60 s of silence in the body, except for
an answer of `text/event-stream`. `readTimeout` keeps its meaning and replaces both defaults; the client properties (or
system properties of the same name) `io.vidocq.cyrano.headers-timeout`, `io.vidocq.cyrano.body-idle-timeout` and
`io.vidocq.cyrano.call-timeout` (milliseconds, `0` for none, a negative or non-numeric value ignored) set each alone;
the call timeout, headers and body together from the sending, has no default, and the wait for the headers is the
shorter of the headers timeout and the call timeout. A wait that runs out fails the call with an `HttpTimeoutException`
(a `ProcessingException` for a synchronous call). The same semantics as the client of Cassini. Behaviour change: a call
that waited longer than a default now fails; `readTimeout=0` or the properties at `0` keep the old wait.

## CYR-001 — Java Modules bypassed via manual copy of compile-scope JARs

- **Opened**: 2026-05-25
- **Last revisited**: 2026-06-03
- **Status**: ✅ FIXED 2026-10-07 — workaround removed (Vidocq/vidocq-parent#13)

### Symptom

The root `pom.xml` of cyrano uses `maven-dependency-plugin` (phase `initialize`) to
copy all compile-scope JARs into `target/javamodules/`, then passes
`--module-path ${project.build.directory}/javamodules` manually to the compiler.

### Minimal Repro

```bash
grep -n "javamodules\|module-path" cyrano/pom.xml
# reveals the two manually configured plugins
```

Without the workaround (removing the `<build>` block), `./mvnw -ntp clean install`
fails on `cyrano-mp-rest-client-api` at the testCompile phase with:

```
[ERROR] module not found: jakarta.annotation
[ERROR] module not found: jakarta.inject
[ERROR] module not found: jakarta.cdi
[ERROR] module not found: jakarta.ws.rs
```

### Root Cause (refined 2026-06-03)

Initial hypothesis (missing `Automatic-Module-Name`) was wrong for most deps:

- ✅ `microprofile-rest-client-api` — initial issue (automatic module only),
  now resolved by the internal repackage module `cyrano-mp-rest-client-api`
  which publishes a real `module-info.class`.
- ✅ `vauban-core`, `vauban-classloader-spi`, `champollion-jsonp`,
  `champollion-jsonb` — **already ship a real `module-info.class`** in their
  published JARs (verified via `unzip -l ~/.m2/repository/.../*.jar`).

The actual remaining cause is **`maven-compiler-plugin` 3.13.0 + Maven 3.9.16
not placing `requires static` dependencies on the `--module-path` automatically**
during the `testCompile` phase. `cyrano-mp-rest-client-api/module-info.java`
declares `requires static jakarta.cdi / jakarta.inject / jakarta.annotation`
(plus `requires transitive jakarta.ws.rs`); without the workaround,
javac receives those API JARs on the classpath instead of the module-path
and fails with `module not found`.

### Resolution Path

1. ✅ ~~Repackage `microprofile-rest-client-api` with an explicit
   `module-info.class`~~ — done via `cyrano-mp-rest-client-api`.
2. ⏳ **Upgrade** `maven-compiler-plugin` to a version that correctly routes
   `requires static` Java Modules deps to `--module-path` during testCompile.
   Track Apache `MCOMPILER` JIRA for the matching fix.
3. ⏳ Alternative: switch the affected `requires static` to non-static where
   feasible (would force the Jakarta APIs onto the compile-scope, raising
   the runtime footprint but simplifying the build).
4. ✅ ~~Narrow the workaround to `cyrano-mp-rest-client-api` only~~ —
   applied 2026-06-03. The `<build>` block that copied compile-scope JARs
   into `target/javamodules` for the whole reactor has been moved into
   `cyrano-mp-rest-client-api/pom.xml`. Verified: `cyrano-api`,
   `cyrano-core`, and `cyrano-cdi-vauban` build cleanly without it
   (BUILD SUCCESS, 69/69 tests pass). Only the repackage module retains
   the workaround.

### Resolution (2026-10-07)
The failure no longer reproduces on main: with the `target/javamodules` copy and the `--module-path` arguments
removed, `clean verify` passes with the same tests (152) and every produced jar (5) keeps the same module
descriptor. Most likely the failure dated from the Maven 4 RC / compiler-plugin 4.0.0-beta era (it does not come
back with compiler plugin 3.13 either). Workaround removed; the shared execution in vidocq-parent goes next
(Vidocq/vidocq-parent#13).

## BUG-20270102-42 — `SseEventPublisher.subscribe(null)` no longer threw a `NullPointerException`

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cyrano-sse-null-subscriber)
- **Module**: `cyrano-core` (`SseEventPublisher.subscribe`)
- **Symptom**: the Reactive Streams TCK test `ReactiveStreamsPublisherTckTest.required_spec109_subscribeThrowNPEOnNullSubscriber`
  failed: a `null` subscriber was counted and wrapped in the subscriber that tracks cancellation, so the delegate
  publisher never saw the `null` and threw nothing (Reactive Streams §1.9).
- **Minimal repro**: `CyranoSseReleaseOnCancelTest.aNullSubscriberIsRefused`.
- **Cause**: the counting of subscribers added for BUG-20270101-218 (the last cancel releases the exchange) wrapped
  the subscriber before anything checked it.
- **Fix**: `subscribe` refuses a `null` subscriber with a `NullPointerException` before it counts, wraps or connects.

## BUG-20270101-211 — The application's SSLContext is dropped when a HostnameVerifier is also set

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-ssl-context-verifier)
### Symptom

With `sslContext(ctx)` and `hostnameVerifier(v)` on one builder, the client ignored `ctx` and validated the server
against the JDK's default trust store (every public authority), without a word. A context that pins a private
authority, or a key manager of the application, was silently replaced.

### Minimal repro

`CyranoSslContextWithVerifierTest.aContextWithAVerifierIsRefusedAtBuild`, red before the fix (the client was built).

### Cause

The verifier is applied by a trust manager that `CyranoSslSupport.buildContext` wraps around the managers of the
stores; an `SSLContext` cannot give its trust managers back, so the context was not used when a verifier was set. The
configuration page said so, without saying what the trust fell back to.

### Fix

`build()` refuses the combination with an `IllegalStateException` (which the builder's contract allows for an invalid
configuration), so that the trust the application chose is never replaced by another. The verifier still works with
`trustStore` and `keyStore`. Wrapping the application's context so that its engines call the verifier, as Cassini's
client does, would keep both; it is left to the maintainer (it needs an `SSLEngine` wrapper of about 150 lines).
## BUG-20270101-217 — A header a post-matching filter removes is still propagated to the clients the resource calls

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-inbound-headers-post-matching)
### Symptom

With `org.eclipse.microprofile.rest.client.propagateHeaders` naming a header, or a `ClientHeadersFactory` that copies
from its incoming headers, a header that a request filter bound after the match (not `@PreMatching`) removed or replaced
was still propagated, with its original value, to the outbound calls of the resource method.

### Minimal repro

`InboundHeadersPostMatchingTest`, red before the fix (the filter does not exist); the unit test stands for the
two request contexts of Cassini (`Invoker.postMatchingContext` builds a second one, with its own copy of the headers).

### Cause

`CyranoInboundHeadersFilter` is `@PreMatching` and keeps the map of the pre-matching context; the filters that run
after the match change a copy. The comment of `InboundHeaders` and BUG-20261205-57 claimed the opposite, and the
only test mutated the very map it had handed out, without a second context.

### Fix

`CyranoInboundHeadersPostMatchingFilter`, a standard `@Provider` at the lowest priority, keeps the headers again once
the other filters bound after the match have run, so that the clients called by the resource see what the resource
sees. The snapshot before the match stays for the clients that the filters before the match call (authentication).
No Cassini-level test is added: it needs the runtime integration tests.
## BUG-20270101-212 — A client has no connect timeout by default

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-default-connect-timeout)
### Symptom

A client that was given no `connectTimeout` waited for the operating system to give up on a connection that never
completes, often a minute or two, holding the calling thread and the request it serves.

### Minimal repro

`CyranoDefaultConnectTimeoutTest` (the transport of a client with no connect timeout has none).

### Cause

`CyranoClientConfiguration` starts with `connectTimeoutMs = -1` and the transport set a timeout only when it was
positive.

### Fix

A connect timeout that was not given is 30 seconds; `0` is the explicit way to ask for no limit, as MP Rest Client
asks. The read timeout keeps no default: a stream of server-sent events is silent for as long as its server chooses, and
a default that cut it would break calls that work. The bound on a whole exchange (a drip-fed body) is not added here.
The configuration page says so.
## BUG-20270101-213 — The server's JSON is written into private fields a class hides

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-hidden-fields-not-filled)
### Symptom

After JSON-B mapped a response, the client wrote the members of the body into the private fields of the response class
that JSON-B leaves alone (not public, no public setter), including a `transient` field and a field whose getter or
setter is `@JsonbTransient`: a field the class hides received what the remote service sent.

### Minimal repro

`CyranoHiddenFieldsNotFilledTest`, red before the fix (`cache`, `hiddenByGetter`, `hiddenBySetter` were patched).

### Cause

`isPatchable` left out only a field that carries `@JsonbTransient` itself.

### Fix

A `transient` field, and a field with a `@JsonbTransient` getter, `is` getter or setter, is no longer patched. The
patch itself stays, for the fields a class does not hide: removing it, or making it opt-in per client, would change
what the clients that rely on it receive; left to the maintainer.
## BUG-20270101-219 — An event stream buffers 256 events, of up to 1 Mi characters each, per subscriber

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-sse-buffer-by-size)
### Symptom

A subscriber that took events more slowly than the server sent them made the stream hold up to 256 events, of the
maximum size (1 Mi characters by default), before it stopped reading the connection: hundreds of MiB per stream.

### Minimal repro

`SseEventPublisherBufferTest.aSubscriberThatAsksForNothingHoldsAFewEventsNotHundreds`: a subscriber with no demand
made the stream read 258 buffers of the body, red before the fix.

### Cause

The `SubmissionPublisher` of the stream had the default buffer, `Flow.defaultBufferSize()` = 256 events, a count and
not a size.

### Fix

The buffer is 16 events: at most 16 times the maximum event size, 16 MiB of characters by default. The events are not
weighed in bytes (a budget by size would need the mapped objects sized); the maximum event size keeps its default.
The configuration page says so. Throughput of a fast subscriber is not changed; a burst is absorbed by the
connection, which the stream reads again as soon as the subscriber takes events.
## BUG-20270101-218 — Cancelling an event-stream subscription releases the exchange only when the server sends again

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-sse-cancel-releases-exchange)
### Symptom

A subscriber of a `Publisher` client method that cancelled while the server was quiet left the HTTP exchange open: the
upstream subscription was cancelled inside `onNext` only, which runs when a buffer arrives.

### Minimal repro

`CyranoSseQuietServerCancelTest.cancellingWhileTheServerIsQuietClosesTheConnection`, red before the fix (the server
did not see the connection close).

### Cause

`subscribe` handed the subscriber to the `SubmissionPublisher` and kept no hook on its cancellation.

### Fix

Each subscriber is wrapped so that its `cancel()` is counted; the last one cancels the body subscription at once (or,
when the response has not come yet, the response is not read) and closes the stream. Not done: cancelling the open
streams when the client is closed (`HttpClient.shutdown()` lets exchanges in progress go on); an idle timeout for
event streams. Both change what a client that is closed while its stream is read does, and are left to the maintainer.
## BUG-20270101-214 — A @PathParam value keeps the characters that delimit matrix parameters

- **Opened**: 2027-01-01
- **Status**: FIXED (fix/cyrano-path-param-matrix-delimiters)
### Symptom

`client.path("alice;role=admin")` requested `/p/alice;role=admin`: a server that strips the matrix parameters of a
segment before it matches (Cassini does) read `alice`, where the caller's code held `alice;role=admin`.

### Minimal repro

`CyranoInvocationHandlerRequestTest.path_param_value_keeps_no_matrix_parameter_delimiter`, red before the fix.

### Cause

`isPathParamByteAllowed` kept every RFC 3986 `pchar`, `;` and `=` among them.

### Fix

`;` and `=` are percent-encoded in a path parameter value: it is one opaque piece of its segment. A server decodes
`%3B` after it matched the segment, so it reads the value the caller gave. Matrix parameters are `@MatrixParam`'s.
This changes the request a client sends for such a value (`alice%3Brole%3Dadmin`, not `alice;role=admin`).

## BUG-20261213-14 — a response body is read into memory without any size limit

- **Date**: 2026-12-13
- **Symptom**: every call that reads its answer (synchronous and `CompletionStage` methods) collected the whole body into a `String` with `HttpResponse.BodyHandlers.ofString()`, however long it was. A service, or a man in the middle of an `http://` address, that answers with a huge `Content-Length` or an endless chunked body grew the heap until `OutOfMemoryError`, which takes down the whole application, not only the call. The read timeout does not help: it measures silence, and a fast endless body is never silent.
- **Repro**: `ResponseBodyLimitTest` (cyrano-core): a server that declares a body longer than the maximum, one that streams past it, one that streams without end, synchronously and asynchronously; the four failure tests failed before the fix (the calls returned, or kept reading).
- **Cause**: `CyranoHttpTransport.send` and `sendAsync` used `BodyHandlers.ofString()`, whose subscriber requests without bound and keeps every byte; nothing on the path checked a length.
- **Status**: FIXED — both read through `BoundedStringBody`, a body subscriber that counts the bytes before handing them to the JDK's string subscriber: a `Content-Length` over the maximum, or a body that goes past it, cancels the exchange and fails it with an `IOException` naming the maximum (a `ProcessingException` for a synchronous call). The maximum is 16 MiB, `CyranoHttpTransport.DEFAULT_MAX_RESPONSE_BODY_BYTES`; the client property `io.vidocq.cyrano.max-response-body-bytes` sets another. The charset of the `Content-Type` is still honoured, UTF-8 by default.

## BUG-20261213-15 — an event stream line, or event, is buffered without any size limit

- **Date**: 2026-12-13
- **Symptom**: for a method that returns a `Publisher`, `SseEventParser` appended every character that is not a line terminator to its line buffer, and every `data:` and comment line to the pending event, until a line terminator, or a blank line, came. A server that never sends one grew the heap until `OutOfMemoryError`; the error is no `RuntimeException`, so the stream was not even closed. The read timeout ends with the headers of an event stream.
- **Repro**: `SseEventParserTest.line_without_terminator_longer_than_the_maximum_fails`, `line_split_across_many_chunks_is_bounded_too`, `data_lines_of_one_event_are_bounded_together`, `comment_lines_of_one_event_are_bounded_too`, `empty_kept_lines_of_one_event_are_bounded_too` (endless `data`, `data:` or `:` lines), and `CyranoSseTransportTest.line_longer_than_the_maximum_fails_the_stream_with_processingException` (a server that sends `data: ` and then 32 MiB without a line terminator); all failed before the fix.
- **Cause**: no bound on the line buffer nor on the lines kept for the pending event.
- **Status**: FIXED — the parser counts the characters of the pending event, its data and comment lines (each one more, for the `\n` that joins it, so that empty lines count too) and the line being read, and throws a `ProcessingException` naming the maximum once they pass it; `SseEventPublisher` then cancels the HTTP exchange and fails the stream with it. The count restarts with each event. The maximum is 1 Mi characters, `SseEventParser.DEFAULT_MAX_EVENT_CHARS`; the client property `io.vidocq.cyrano.max-sse-event-chars` sets another.

## BUG-20261128-09 — an empty element of a list header becomes an entry

- **Date**: 2026-11-28
- **Symptom**: `ClientRequestContext.getAcceptableMediaTypes()` and `getAcceptableLanguages()`, and `ClientResponseContext.getAllowedMethods()`, turned an empty element of the `Accept`, `Accept-Language` or `Allow` header into an entry: `Allow: get,, post` gave the methods `GET`, `""` and `POST`; `Accept: text/plain, ,application/json` gave an empty media type. RFC 9110 §5.6.1: a recipient must parse and ignore empty list elements. Found by Error Prone's StringSplitter check (#832).
- **Repro**: `CyranoClientRequestContextTest.empty_entries_of_accept_headers_name_nothing` and `CyranoClientResponseContextTest.empty_entries_of_the_allow_header_name_no_method`; both failed before the fix.
- **Cause**: the elements were split on `,` and each one, trimmed, was parsed without checking it was blank (`String.split` only dropped the trailing empty elements).
- **Status**: FIXED (branch `refactor/cyrano-errorprone`) — the three methods split with `split(",", -1)` and skip the blank elements.

## BUG-20261102-05 — a hot reload keeps the previous application layers reachable through Cyrano's statics

- **Date**: 2026-11-02
- **Symptom**: in `vidocq dev`, 15 hot reloads of an application that calls a REST client left 16 live `VaubanClassLoader`s instead of one (about 0.8 MB of heap per reload): the static audit of vidocq-workspace#40 (item 25) traced the chain with a heap dump.
- **Repro**: `ClientProxyLayerLeakTest` (a layer whose client interface was resolved, through the generated tier and through the run-time tier, is collectable once dropped) and `JsonbHolderResetTest` (the shared `Jsonb` is dropped by `CyranoMaintenance.resetCaches()`); both failed before the fix. `CyranoLayerCleanupTest` (cyrano-cdi-vauban): destroying the container drops the caches.
- **Cause**: `ClientProxyRegistry.CACHE` and `CyranoProxyCache.CACHE` were JVM-wide `ConcurrentHashMap`s keyed by the client interface `Class` (`resetForTests` is test-only), and `JsonbHolder` held one `Jsonb` for the life of the JVM, whose index holds the entity classes of the layer that used it first. The Cyrano library sits in the parent layer, so these statics outlive every application layer.
- **Status**: FIXED — both proxy caches are `ClassValue`s, so an entry lives and dies with its interface; the `Jsonb` is dropped by `CyranoMaintenance.resetCaches()`, which the Vauban integration calls when the container is destroyed (`@BeforeDestroyed(ApplicationScoped.class)`). The reflective fallbacks are unchanged.

## BUG-20261102-01 — a client call reads and writes by reflection on every request

- **Date**: 2026-11-02
- **Symptom**: the reflection audit of 2026-11-02 traced, per client call: `patchPrivateFieldsFromJson` re-reading the JSON body with `JsonProvider.provider()` (a `ServiceLoader` scan and a `newInstance`) and writing private fields through `getDeclaredFields` + `privateLookupIn` + `VarHandle`; `applyClientHeadersFactory` reading `@RegisterClientHeaders` and creating a new `ClientHeadersFactory`; `CyranoCdiProviderInstantiator.interceptorBindings` reading annotations and creating annotation proxies.
- **Repro**: `CyranoPerRequestReflectionTest` (a factory created 3 times for 3 calls; the fields to fill found once per class, none for a public-fields DTO; a private field without accessor still filled), `CyranoCdiBindingsCacheTest` (two reads, two arrays).
- **Cause**: nothing was kept between calls: the private-field patch looked the fields up and parsed the body again for every response, even for classes with no such field; the factory and the bindings were simply not kept.
- **Status**: FIXED (branch `fix/per-request-reflection`) — the private-field patch keeps its behaviour (it is the fallback for types without a generated JSON-B binding, on any container) but finds the fields to fill and their `VarHandle`s once per class (`ClassValue`): a class with no such field — most DTOs — is not parsed a second time. It now only fills fields JSON-B's default visibility leaves alone (not public, no public setter): writing the fields JSON-B already filled again put the raw JSON over a value an adapter had converted. The `ClientHeadersFactory` is created once per client interface and handler; the interceptor bindings are read once per client method and instantiator (no global cache: a reloaded application does not keep the previous classes). MP Rest Client TCK unchanged. The reflection the trace attributes to `CyranoHttpTransport.send` is inside the JDK `HttpClient`.

## BUG-20260712-01 — hardcoded implementation version constant in the published api artifact

- **Date** : 2026-07-12
- **Statut** : FIXED (branch fix/build-derived-version — ships with the next release)
- **Module touché** : Cyrano.IMPLEMENTATION_VERSION (cyrano-api/Cyrano.java)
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

## BUG-20261008-01 — RestClientBuilder.newBuilder() throws ServiceConfigurationError on the module path

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/module-info-in-place — ships with the next release)
- **Affected modules**: `io.vidocq.cyrano.mp.rest.client.api`, `io.vidocq.cyrano.core` (module descriptors)
- **Symptom**: on the module path, no Rest Client can be created. `RestClientBuilder.newBuilder()` throws
  `ServiceConfigurationError: org.eclipse.microprofile.rest.client.spi.RestClientBuilderResolver: module
  io.vidocq.cyrano.mp.rest.client.api does not declare 'uses'`; a builder obtained from
  `CyranoRestClientBuilderResolver` directly fails the same way in cyrano-core (`RestClientBuilderListener:
  module io.vidocq.cyrano.core does not declare 'uses'`), at creation and again in `build()`. The CDI path
  (`CyranoRestClientSyntheticCreator`) calls `RestClientBuilder.newBuilder()`, so `@Inject @RestClient` is
  affected too. Invisible on the class path, where every test and the TCK run.
- **Minimal repro**: put cyrano-api, cyrano-core, cyrano-mp-rest-client-api and their dependencies on a plain
  `--module-path` and call `RestClientBuilder.newBuilder()`. Also reproduced on the Vidocq runtime: the
  vidocq-runtime-cassini-rest-example jlink image with the Rest Client extension added answers a request
  calling `RestClientBuilder.newBuilder()` with the `ServiceConfigurationError` above (Cyrano bricks in the
  boot layer, the application in the Vauban child layer).
- **Root cause**: the MicroProfile API (`RestClientBuilder.newBuilder()`,
  `RestClientBuilderResolver.instance()`) and Cyrano (`CyranoRestClientBuilderResolver`,
  `CyranoRestClientBuilder`) look services up with `ServiceLoader`, which a named module may only do for
  services its descriptor `uses`. Missing: `uses RestClientBuilderResolver` and `uses
  RestClientBuilderListener` in the repackaged API, `uses RestClientBuilderListener` and `uses
  RestClientListener` in cyrano-core. Nothing in the Vidocq runtime adds them: the Vauban application layer
  only synthesises `provides` (and only for re-layered application modules), and the `io.vidocq.cyrano`
  bricks stay in the boot layer.
- **Investigations**:
  - 2026-10-08: found while moving cyrano's tests to the module path (late module-info workaround removal).
    Fixed with the four `uses`; module-path tests in cyrano-mp-rest-client-api (`RestClientBuilderLookupTest`)
    and cyrano-core (`CyranoRestClientBuilderResolverTest`) look the resolver and the listeners up from
    another module (a jar defined in a child layer). Before the fix they failed with the errors above, as did
    55 existing cyrano-core tests once on the module path.

## BUG-20261008-02 — runtime-fallback proxy cannot be defined for an interface of another named module

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected module**: `io.vidocq.cyrano.core` (`CyranoProxyGenerator`, runtime fallback tier)
- **Symptom**: on the module path, `build()` of an interface without a generated `$$CyranoClient`, declared in
  another named module, fails even when that module follows the error message's advice
  (`opens <pkg> to io.vidocq.cyrano.core`): first `IllegalAccessException: module io.vidocq.cyrano.core does
  not read module <host>`, then, with that read added, `IllegalAccessError: class <pkg>.Cyrano$<Iface> (in
  module <host>) cannot access class io.vidocq.cyrano.internal.CyranoInvocationHandler (in module
  io.vidocq.cyrano.core) because module io.vidocq.cyrano.core does not export io.vidocq.cyrano.internal to
  module <host>`.
- **Minimal repro**: module `probe.app` (`requires io.vidocq.cyrano.core; opens probe.app to
  io.vidocq.cyrano.core;`) builds a client for its own `@Path` interface on a plain module path. It works only
  with `--add-reads io.vidocq.cyrano.core=probe.app --add-exports
  io.vidocq.cyrano.core/io.vidocq.cyrano.internal=probe.app`.
- **Root cause hypothesis**: the proxy is defined in the host's package (`privateLookupIn` +
  `defineClass`) and extends/uses `io.vidocq.cyrano.internal` types, but cyrano-core neither adds a read edge
  to the host module nor exports its internal package to it. A module may do both for itself at run time
  (`Module.addReads`, `Module.addExports` from cyrano-core), or the proxy could depend on exported SPI types
  only. Not live for clients generated by cyrano-processor (generated tier), nor on the class path (TCK).
- **Investigations**:
  - 2026-10-08: reproduced in a cyrano-core module-path test: an explicit module `cyrano.test.host`
    (`requires io.vidocq.cyrano.mp.rest.client.api; opens io.vidocq.cyrano.test.host to io.vidocq.cyrano.core;`,
    written with the Class-File API, defined in a child layer) fails with `IllegalAccessException: module
    io.vidocq.cyrano.core does not read module cyrano.test.host`. Fixed both halves: cyrano-core adds the read
    edge to the host module for itself (`Module.addReads`, allowed for the caller's own module), and the
    generated proxy no longer refers to `io.vidocq.cyrano.internal`: it holds a bound `MethodHandle` to
    `CyranoInvocationHandler.invoke` (called with `invokeExact`) and a `Runnable` for `close()`, both
    `java.base` types. The host module therefore needs nothing but the `opens` the error message names: it
    does not have to read cyrano-core, and cyrano-core exports nothing more. A zero-opens path exists already:
    clients generated by cyrano-processor. Defining the proxy elsewhere than in the interface's package (a
    dynamic module, as `java.lang.reflect.Proxy` does) would only help public interfaces of exported packages,
    so the `opens` stays the documented requirement of the runtime fallback.
- **Investigations**:
  - 2026-10-08: seen when moving the cyrano-processor and cyrano-cdi-vauban tests to the module path; their
    surefire `argLine` stands in for the read and the export until this is fixed.

## BUG-20261008-03 — RestClientBuilderListener.onNewBuilder runs up to three times per builder

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected module**: `io.vidocq.cyrano.core` (`CyranoRestClientBuilderResolver`, `CyranoRestClientBuilder.build`)
- **Symptom**: every `RestClientBuilderListener` is notified several times for one builder. A builder from
  `RestClientBuilder.newBuilder()` is notified by the MicroProfile API, again by `CyranoRestClientBuilderResolver.newBuilder()`,
  and once more by `build()`; a listener that registers a provider registers it again on the same builder (no-op, but
  a listener that counts or adds a non-idempotent configuration sees the duplicates). Module-path probe: 5 calls for
  3 builders.
- **Minimal repro**: a `RestClientBuilderListener` that counts its calls; `RestClientBuilder.newBuilder().baseUri(u).build(Api.class)`
  counts 3.
- **Spec**: MP Rest Client 4.0 API, `RestClientBuilderListener` Javadoc: implementations "will be notified when new
  RestClientBuilder instances are being constructed" and `onNewBuilder` "will be called when the RestClientBuilder is
  constructed, not when its build method is invoked". The API's own `RestClientBuilder.newBuilder()` does the
  notification (it loops over `ServiceLoader.load(RestClientBuilderListener.class)` after calling the resolver), so the
  implementation must not notify again — neither in the resolver nor in `build()`. TCK `RestClientBuilderListenerTest`
  only checks that the listener ran (a registered filter wins).
- **Root cause**: the resolver and `build()` each run their own listener loop on top of the API's.
- **Investigations**:
  - 2026-10-08: the module-path test (`CyranoRestClientBuilderResolverTest`) counted 2 calls after
    `RestClientBuilder.newBuilder()` and 3 after `build()`. Fixed: the resolver returns a bare builder and
    `build()` no longer runs builder listeners; `RestClientBuilder.newBuilder()` notifies each listener once. A
    builder taken from `CyranoRestClientBuilderResolver.newBuilder()` directly is not notified (the resolver is the
    SPI behind `newBuilder()`; Cyrano's own CDI path goes through `RestClientBuilder.newBuilder()`).

## BUG-20261008-04 — build() registered TCK providers by class name when no listener was found

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected modules**: `io.vidocq.cyrano.core` (`CyranoRestClientBuilder.applyTckListenerFallback`), `cyrano-tck`
  (`VaubanTckBootstrap`)
- **Symptom**: `CyranoRestClientBuilder.build()` held a branch keyed on the TCK's own class names: for the interface
  `org.eclipse.microprofile.rest.client.tck.interfaces.SimpleGetApi`, when no `RestClientListener` had been found, it
  registered `ReturnWith200RequestFilter` (or `ReturnWith500RequestFilter`) and called
  `SimpleRestClientListenerImpl.onNewClient` itself — the outcomes `RestClientBuilderListenerTest` and
  `RestClientListenerTest` check. Those two TCK tests passed without the listeners ever being discovered.
- **Minimal repro**: make `applyTckListenerFallback` return at once and run
  `-Ptck,tck-official -pl cyrano-tck -am verify -Dtest='RestClientBuilderListenerTest,RestClientListenerTest'`: both
  fail (`HTTP 500`; `The RestClientListener impl was not invoked expected [500] but found [200]`).
- **Root cause**: a harness gap hidden by a workaround in production code. The TCK deployments ship the listener and
  its `META-INF/services` file in a library jar (`WebArchive.addAsLibrary`); `VaubanTckBootstrap` put only the
  archive's loose resources on the deployment class loader, so `ServiceLoader` never saw the services file.
- **Investigations**:
  - 2026-10-08: found while fixing BUG-20261008-03. Fixed the harness: the deployment class loader also covers the
    archive's `WEB-INF/lib/*.jar`, as a servlet container would (classes still resolve parent-first). With that, both
    TCK tests pass with the fallback disabled; the fallback is removed. No other TCK class name remains in the
    production modules.

## BUG-20261008-05 — an asynchronous method can run its response filters on the caller's thread

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected module**: `io.vidocq.cyrano.core` (`CyranoInvocationHandler`, `CompletionStage` return path)
- **Symptom**: TCK `AsyncMethodTest.testInterfaceMethodWithCompletionStageObjectReturnIsInvokedAsynchronously` failed
  once on cyrano#24's CI (head fe24ec02): `AssertionError: did not expect [3] but found [3]` (AsyncMethodTest.java:143)
  — the response filter ran on the thread that called the client method. It passed locally on the same head.
- **Minimal repro**: an interface method returning `CompletionStage<String>`, a `ClientResponseFilter` that records its
  thread, no `executorService(...)` on the builder, and a response that is complete before `invoke` attaches its
  continuation (fast local server; deterministically: a transport whose `sendAsync` returns a completed future). Same
  with a request filter that calls `abortWith`.
- **Root cause**: with no executor configured, `asyncCallbackExecutor()` is `Runnable::run`. `sendAsync(...)
  .thenApplyAsync(fn, Runnable::run)` runs `fn` on whichever thread completes the future — or on the calling thread
  when the future is already complete. The `abortWith` path builds the result on the calling thread and returns
  `completedFuture`. Response filters, `MessageBodyReader`s, `ResponseExceptionMapper`s and
  `AsyncInvocationInterceptor.applyContext` then run on the caller's thread, which the TCK forbids for asynchronous
  methods.
- **Investigations**:
  - 2026-10-08: `CyranoInvocationHandlerTest` reproduces both paths deterministically (a transport whose `sendAsync`
    returns a completed future; a request filter calling `abortWith`): the response filter ran on `main`. Fixed: with no
    executor service configured, the response is processed on a new virtual thread, and the `abortWith` path completes
    through the same executor (`supplyAsync`) instead of returning `completedFuture`. With an executor service set on
    the builder, that executor is used, as before.

## BUG-20261008-06 — no @RestClient bean for an application's interface when the extension runs at build time

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected module**: `io.vidocq.cyrano.cdi.vauban` (`CyranoRestClientCdiExtension.synthesizeRestClientBeans`)
- **Symptom**: on the Vidocq runtime, `@Inject @RestClient GreetingClient` fails: at run time `DeploymentException:
  Unsatisfied dependency: field RelayResource.greetings of type ... GreetingClient with qualifiers [@Any, @RestClient]`
  when the extension is not on the annotation-processor path (the Vauban processor only warns that the BCE "will not
  run", and the runtime skips extensions for archives the processor already handled); with the extension on the
  processor path, the same message becomes a compilation error.
- **Minimal repro**: compile a `@RegisterRestClient` interface and a bean injecting it with `@Inject @RestClient`, with
  vauban-processor and cyrano-cdi-vauban on the processor path: `[Vauban] Unsatisfied dependency`.
- **Root cause**: the `@Enhancement` phase collects the interface (by its lang-model `ClassInfo`), but `@Synthesis`
  registers the bean with `components.addBean(Class)`, after loading the interface by name; at build time the interface
  is being compiled and cannot be loaded, so the extension skips it silently ("Vauban has already reported the
  classpath error", which it has not). No bean is synthesised, none is recorded for the runtime.
- **Investigations**:
  - 2026-10-08: reproduced on the Vidocq runtime with a Rest Client example (vidocq branch
    pr/ybl/rest-client-module-path): without the extension on the processor path the processor warns and the runtime
    fails with the unsatisfied dependency; with it, compilation fails the same way. Fixed: when the interface cannot be
    loaded, `@Synthesis` declares the bean with `addBean(Object.class).type(types.ofClass(info))`, the creator loading
    the interface by name when it builds the client. `CyranoRestClientCdiExtensionTest` (language-model doubles, an
    interface name no loader knows) saw no bean declared before the fix. The bean type then reaches the runtime only
    with vauban BUG-20261008-01 fixed (the synthetic metadata dropped language-model types). On Vidocq the extension
    reaches the processor through the new `vidocq-runtime-cyrano-rest-client-extension-codegen` bundle, which
    `vidocq:checkpom` now requires.

## BUG-20261008-07 — every Rest Client application gets reactive-streams, an automatic module, and cannot be linked

- **Date**: 2026-10-08
- **Status**: FIXED (branch pr/ybl/rest-client-module-path — ships with the next release)
- **Affected module**: `cyrano-core` (POM)
- **Symptom**: on the Vidocq runtime, `vidocq:jlink` fails as soon as the application depends on the Rest Client
  extension: `jlink does not support automatic modules: org.reactivestreams`. `org.reactivestreams:reactive-streams`
  1.0.4 has no module descriptor, only `Automatic-Module-Name`, and came with cyrano-core as a compile dependency.
- **Minimal repro**: an application depending on `vidocq-runtime-cyrano-rest-client-extension`, `mvn package` with
  the `vidocq:jlink` goal (vidocq `vidocq-runtime-cyrano-rest-client-example`).
- **Root cause**: cyrano-core needs Reactive Streams only for clients whose methods return `Publisher` (MP Rest Client
  4.0 server-sent events). Its descriptor already says so (`requires static org.reactivestreams`) and the invocation
  handler recognises `Publisher` by name, but the POM made the jar a transitive dependency of every client.
- **Investigations**:
  - 2026-10-08: the dependency is now `optional`: cyrano-core still compiles and tests against it, the TCK runners get
    it from the TCK (reactive-streams-tck), and an application that returns `Publisher` declares it — the
    jar is an automatic module, so such an application cannot be linked until an explicit `org.reactivestreams` module
    is available. With the change, the Vidocq Rest Client example links with `vidocq:jlink` and its image answers
    through the client.

## BUG-20261028-01 — the processor skips every interface with two @ClientHeaderParam on one element

- **Date**: 2026-10-28
- **Status**: FIXED (branch test/coverage-core — ships with the next release)
- **Affected module**: `cyrano-processor` (`CyranoClientProcessor.collectHeaders`)
- **Symptom**: an interface or a method carrying two `@ClientHeaderParam` with distinct names (valid per MP Rest
  Client 4.0 §7.2, which only forbids the same name twice on one target) gets no `$$CyranoClient`: the processor
  notes `header 'X-A' declared multiple times` and leaves the interface to the runtime fallback. Behaviour stays
  correct (the runtime scanner accepts the interface), but the APT-first path (codegen audit CG-01) is lost for
  such clients.
- **Minimal repro**: compile with the processor
  `@RegisterRestClient @ClientHeaderParam(name = "X-A", value = "a") @ClientHeaderParam(name = "X-B", value = "b") interface TwoHeaders { @GET String get(); }`
  — no `TwoHeaders$$CyranoClient` is generated.
- **Root cause**: `Element.getAnnotationsByType(ClientHeaderParam.class)` already looks through the
  `@ClientHeaderParams` container of the repeated annotations; the processor also added the container's values, so
  each header was counted twice.
- **Investigations**:
  - 2026-10-28: found while covering the processor for SonarQube. The container is no longer read separately.
    Regression test: `CyranoClientProcessorCoverageTest.twoDistinctClientHeaderParams_onOneElement_areGenerated`
    (and `CyranoClientProcessorDefinitionsTest.a_method_header_overrides_the_interface_header_of_the_same_name`).

## BUG-20261028-11 — an exception thrown by an intercepted client method reaches the caller as InvocationTargetException

- **Date**: 2026-10-28
- **Status**: FIXED in cyrano (defensive unwrap); container-side cause to report to Vauban — regression test
  `CyranoCdiProviderInstantiatorTest#exceptions_of_the_invocation_cross_the_interceptor_chain`
- **Affected module**: `cyrano-cdi-vauban` (`CyranoCdiProviderInstantiator`)
- **Symptom**: when a CDI interceptor is bound to a Rest Client method (MP Rest Client 4.0 §4.2.4), any exception
  thrown by the invocation — a `WebApplicationException` of the default mapper (§8), a checked exception of a
  `ResponseExceptionMapper`, a `ProcessingException` — comes out of `aroundInvoke` wrapped in
  `java.lang.reflect.InvocationTargetException` instead of unchanged.
- **Minimal repro**: on a Vauban container with an `@Interceptor` bound to the method,
  `new CyranoCdiProviderInstantiator().aroundInvoke(target, method, args, () -> { throw new IOException(); })`
  throws `InvocationTargetException` whose cause is the `IOException`.
- **Root cause**: Vauban's `VaubanInterceptor.intercept` calls the `@AroundInvoke` method with `Method.invoke` and
  lets the `InvocationTargetException` escape, while `Interceptor.intercept` must throw what the interceptor method
  throws (Jakarta Interceptors 2.2 §2.5: `InvocationContext.proceed` and the interceptor see the target's own
  exception). `CyranoCdiProviderInstantiator` passes that wrapper on as is.
- **Investigations**:
  - 2026-10-28: found by a new unit test; the TCK `CDIInterceptorTest` only exercises a method that returns
    normally. The container-side cause belongs to Vauban and is to be reported there.
  - 2026-10-28: `CyranoCdiProviderInstantiator` now rethrows the cause of an `InvocationTargetException` coming out of
    `Interceptor.intercept` when it is an `Exception`, so the caller sees the invocation's own exception whatever
    the container does.
  - 2026-10-28: an `Error` of the invocation still came out wrapped, and `error_of_the_invocation_is_not_lost_in_the_
    interceptor_chain` only checked that it was the root cause. The unwrap now rethrows an `Error` as itself too,
    and the test requires the error unchanged. The container-side cause is fixed in Vauban (vauban#229,
    VAU-INT-010); the defensive unwrap stays for the containers that still wrap.

## BUG-20261028-21 — the response media type handed to a MessageBodyReader ignores most Content-Type headers

- **Date**: 2026-10-28
- **Status**: FIXED (branch test/coverage-invocation)
- **Affected module**: `cyrano-core`
- **Symptom**: a `MessageBodyReader` registered on a client receives `*/*` as media type instead of the response
  `Content-Type` whenever the server does not spell the header exactly `Content-Type` — e.g. the JDK `HttpServer`
  (`Content-type`) or any HTTP/2 server (always lower case).
- **Minimal repro**: a server answering `Content-type: text/plain`, a client method returning a type read by a
  registered reader that records its `mediaType` argument: it gets `*/*`
  (`CyranoInvocationHandlerResponseTest.registered_reader_reads_the_body_with_the_response_media_type_spec_section4_2`).
- **Root cause**: `CyranoInvocationHandler.extractResponseMediaType` looked the header up with a case-sensitive
  `getHeaders().get("Content-Type")`, while HTTP header names are case-insensitive (RFC 9110 §5.1).
- **Fix**: the lookup goes through `CyranoClientResponseContext.getHeaderString`, which is case-insensitive.
- **Regression test**: the test above (red before the fix, green after).

## BUG-20261029-02 — what the client interface declares does not apply to a method it inherits

- **Date**: 2026-10-29
- **Status**: FIXED (branch fix/client-interface-annotations)
- **Affected module**: `cyrano-core`, `cyrano-cdi-vauban`
- **Symptom**: for a method the client interface inherits from a super-interface, the type-level declarations of the
  client interface were looked up on the super-interface instead:
  - a `@ClientHeaderParam(value = "{computed}")` whose `computed` default method is on the client interface fails
    every call with `IllegalStateException: @ClientHeaderParam method not found: …Base#computed`;
  - a `@RegisterClientHeaders` factory on the client interface is never called;
  - a CDI interceptor binding on the client interface does not surround the call.
- **Minimal repro**: `InheritedClientMethodTest` (cyrano-core), and
  `CyranoCdiProviderInstantiatorTest.the_client_interface_binding_surrounds_an_inherited_method`.
- **Root cause**: `CyranoInvocationHandler` and `CyranoCdiProviderInstantiator` used `Method.getDeclaringClass()`
  as the client interface; it is the super-interface for an inherited method.
- **Fix**: `RequestSpec` carries the client interface. Compute methods are looked up there, then on the declaring
  super-interface (its static methods are not inherited). `@RegisterClientHeaders` is read there. The SPI gains
  `ProviderInstantiator.aroundInvoke(Class<?> clientInterface, …)`, whose default delegates to the former method;
  the CDI side takes the method's bindings, then the client interface's, then the declaring super-interface's,
  the nearest declaration winning for each binding type.
- **Regression tests**: the two tests above.

## BUG-20261029-01 — a client interface that parameterizes a generic super-interface cannot be built, or reads the wrong type

- **Date**: 2026-10-29
- **Status**: FIXED (branch fix/generic-super-interface)
- **Affected module**: `cyrano-processor`, `cyrano-core`
- **Symptom**: with `interface Echo<T> { @POST String post(T body); @GET T get(String id); }` and
  `@RegisterRestClient interface EchoClient extends Echo<String> {}`:
  - compiled with the processor, `build(EchoClient.class)` throws `RestClientDefinitionException: Descriptor method
    post[class java.lang.String] not found on t.EchoClient — stale generated class?`;
  - compiled without it, `get` reads the response as `Object`, so through JSON-B (`JsonParsingException` on a
    `text/plain` body);
  - redeclaring `@GET String get(String id)` in `EchoClient` makes javac add a bridge `Object get(String)` carrying
    the same annotations: the runtime proxy overrides it as a client method with an `Object` return, and a call
    through `Echo` reads the body as JSON.
- **Minimal repro**: `GenericSuperInterfaceTest` (cyrano-processor), with and without the processor.
- **Root cause**:
  - the processor wrote in the descriptor the parameter types as the client interface binds them (`post(String)`),
    while the runtime looks the method up by its JVM signature (`post(Object)`);
  - both paths took the return type from `Method.getGenericReturnType()`, which reports the type variable `T` of
    the declaring interface, never resolved against the client interface;
  - the runtime scanner kept every public method of `getMethods()`, bridges and default methods included, while
    the processor keeps the abstract ones only.
- **Fix**: the descriptor carries the erasure of the declared parameter types; `GenericTypes.returnType` replaces
  the type variables of the return type by what the client interface binds them to (also inside `List<T>`, `T[]`,
  through a chain of super-interfaces), on the generated and the runtime paths; the runtime scanner keeps the
  abstract methods only, like the processor.
- **Regression tests**: `GenericSuperInterfaceTest` (4 cases, red before), `GenericTypesTest`.

## BUG-20261029-03 — a private nested client interface fails the build

- **Date**: 2026-10-29
- **Status**: FIXED (branch fix/private-nested-client)
- **Affected module**: `cyrano-processor`
- **Symptom**: compiling a `@RegisterRestClient` interface declared `private` inside a class, with the processor on
  the processor path, fails the build: `t.Outer.Hidden has private access in t.Outer`.
- **Minimal repro**: `GeneratedClientEndToEndTest.privateNestedInterface_compilesAndIsServedByTheFallback`.
- **Root cause**: the generated `$$CyranoClient` is a top-level class of the interface's package, which cannot
  implement a private nested interface (nor a local one, nor one nested in a private type). The processor emitted
  it anyway, against its rule never to fail a build.
- **Fix**: the processor skips such an interface with a NOTE; the runtime fallback serves it.
- **Regression test**: the test above (red before the fix).

## BUG-20261102-02 — the base URI lookup reads MicroProfile Config by reflection on every client creation

- **Opened**: 2026-11-02
- **Status**: ✅ FIXED 2026-11-02

### Symptom

`CyranoBaseUriResolver.defaultMpConfigLookup()` resolved `ConfigProvider` and `Config` with `Class.forName` and
`getMethod`, then called `getConfig` and `getOptionalValue` through `Method.invoke`, even in a Vidocq application
where the MicroProfile Config API (Ravel) is on the module path.

### Minimal Repro

```bash
grep -n "forName\|getMethod\|invoke" cyrano-cdi-vauban/src/main/java/io/vidocq/cyrano/cdi/internal/CyranoBaseUriResolver.java
```

### Root Cause

`cyrano-cdi-vauban` did not depend on the MicroProfile Config API, so reflection was the only way to read it.

### Resolution

`requires static org.eclipse.microprofile.config` plus an optional `ravel-mp-config-api` dependency: the API is read
directly when it is present. The reflective lookup is unchanged and stays the fallback when the API is not readable
(portable containers, class path setups). `CyranoBaseUriDirectConfigTest` covers both lookups.

## BUG-20261102-03 — computed headers and `@BeanParam` fields are read by reflection on every call of a generated client

- **Opened**: 2026-11-02
- **Status**: ✅ FIXED 2026-11-02

### Symptom

Even when `cyrano-processor` generated the client, each call invoked the `@ClientHeaderParam("{method}")` compute
methods with `Method.invoke` and read each `@BeanParam` field with `Field.get`.

### Minimal Repro

```bash
grep -n "dm.invoke\|fb.field().get" cyrano-core/src/main/java/io/vidocq/cyrano/internal/CyranoInvocationHandler.java
```

### Root Cause

The generated descriptor named the compute methods and fields only; the runtime resolved and used them reflectively.

### Resolution

The processor now emits a call of each compute method it can reach (`DynamicHeaderDescriptor.compute`) and a read of
each field it can reach (`BeanField.accessor`). Private methods and fields, descriptors generated before this change
and clients found by the scanner keep the reflective path, unchanged. Covered by
`CyranoClientProcessorCoverageTest.computeMethodsAndBeanFieldsAreReadByGeneratedCode` and
`DescriptorConverterTest.generatedReadsAreUsedAndTheReflectiveOnesKeptForTheRest`.

## BUG-20261102-04 — the CDI interceptors of a client are created on every call and never destroyed

- **Opened**: 2026-11-02
- **Status**: ✅ FIXED 2026-11-02

### Symptom

`CyranoCdiProviderInstantiator.aroundInvoke` resolved the interceptors and created a new instance of each one, with a
new `CreationalContext`, on every call of a client method, and never released them: one allocation per interceptor per
call, and `@Dependent` interceptors were never destroyed, so their `@PreDestroy` never ran and what they held leaked.

### Minimal Repro

`CyranoInterceptorLifecycleTest`: an interceptor counting its instances gives 10 instances for 10 calls, and 0
`@PreDestroy` after the client is released.

### Root Cause

Nothing kept the instances, and the client's close (`markClosed`) did not reach the instantiator.

### Resolution

The instantiator (one per client) keeps one instance per interceptor, as for any intercepted bean instance, and the
interceptor chain of each method. `ProviderInstantiator.release()` (no-op by default) is called by `markClosed` and
releases the creational contexts, so `@PreDestroy` runs; a closed client creates no interceptor again. A sub-resource
proxy shares its client's instantiator. Containers other than Vauban go through the same portable `BeanManager` calls.

## BUG-20261123-47 — `<interface>/mp-rest/scope` set at start is ignored in a frozen application

- **Opened**: 2026-11-23
- **Status**: REOPENED 2026-12-04 as BUG-20261205-60: the fix does not reach a packaged application. What follows is
  true where the extension sees the interface at start. FIXED in `01ee4b4b7` — option 2, chosen by the maintainer on 2026-11-23: an application started
  with `-D` must see the key. The study of start-time configuration against frozen extensions is Vidocq/vidocq#763.

### Symptom

`CyranoRestClientCdiExtension.discoverRegisterRestClient`, an `@Enhancement` phase, reads
`<fqn>/mp-rest/scope` and `<configKey>/mp-rest/scope` from MicroProfile Config (`resolveConfigScope`) and gives the
synthetic `@RestClient` bean that scope at `@Synthesis`. Since Vidocq/vauban#288 a packaged application does not run
its build compatible extensions: `vidocq:generate` runs them once at build and the start loads the record. The scope
is then the one the build machine's configuration gave (the application's `microprofile-config.properties`, the build
machine's environment and system properties); a key set at start (environment variable, `-D`, an outside config
source) does nothing, with no message. It breaks the workspace rule "compute from the classes of the deployment only".

### Minimal Repro

`CyranoScopeConfigAtStartTest`: the key set after `freezeExtensions` and before the start gives a `Dependent` bean
instead of `ApplicationScoped` (`scopeKeySetAtStartAppliesWhenTheStartReadsAFrozenRecord`, `@Disabled` while this
entry is open; red when run with `-Djunit.jupiter.conditions.deactivate=org.junit.*DisabledCondition`). The same key
applies when the start runs the extension (`scopeKeySetAtStartAppliesWhenTheStartRunsTheExtension`, green).

### Root Cause

The scope of a synthetic bean is fixed when `@Synthesis` registers it: at build in a frozen application. The
specification makes it a configuration value, which belongs to the start.

### Options

1. **Scope from the annotation at build, the key checked at start.** The extension decides the scope from the
   interface's annotations only and hands the interface names and their build-time scopes to a `Startup` observer
   (`withParam`), which throws a `DeploymentException` when a `/mp-rest/scope` key names another scope: the start
   fails with a message (put the scope on the interface, or rebuild) instead of ignoring the key. Follows every rule;
   a start-time key never changes the scope of a frozen application, which departs from the specification there.
2. **Run Cyrano's extension at each start.** It asks `ExtensionPhase.isBuildTime()` (as Heisenberg's
   `InterceptorPriorityExtension`) and the start runs it again, alone. Specification behaviour everywhere; costs a
   `@RegisterRestClient` scan at each start, and the "last resort" of the rules.
3. **Document the limitation** (what this change does in `reference.adoc`), keep the behaviour.

Options 1 and 3 can be combined: 3 now, 1 as the fix.

### Fix

Option 2. `discoverRegisterRestClient` asks `ExtensionPhase.isBuildTime()` (through `runsAtBuildTime()`, which
answers `false` without `vauban-api`, as Heisenberg's `InterceptorPriorityExtension`). Vauban therefore runs the
extension again at each start of a frozen application, where the key is read; at build the key is not read, and the
frozen record keeps the scope of the interface. The whole extension reruns, not a class of its own: the scope is
given when `@Synthesis` registers the bean, so the registration has to run where the key is read. Cost: the
`@RegisterRestClient` scan of the deployment at each start.

`CyranoScopeConfigAtStartTest`: `scopeKeySetAtStartAppliesWhenTheStartReadsAFrozenRecord` is enabled, and checks
that `ranAtStart()` lists the extension (red before the fix: the list was empty);
`withoutAScopeKeyAFrozenRecordKeepsTheScopeOfTheInterface` checks the frozen case without a key, with a single bean.
`reference.adoc` documents the behaviour in place of the limitation.

### Client proxies of an `@ApplicationScoped` client (checked with this entry)

The finding that the extension lists no `@ClientProxies` does not apply: the client interfaces are the
application's, which the brick cannot name. In a frozen application, the freeze writes the client proxy of a
synthetic bean whose interface sits next to a component provider (Vidocq/vauban#342), which an application compiled
with `vauban-processor` has. (2026-12-04: it does not for a client of a packaged application, whose bean the freeze
never sees. The first call answers 500: BUG-20261205-59.) Where the extensions run at start (`vidocq:dev`, tests, a TCK deployment) Vauban still
builds a `java.lang.reflect.Proxy` and prints `RUNTIME CODE GENERATION FALLBACK` for each normal-scoped client
(seen in `CyranoScopeConfigAtStartTest`). Closing that gap would need `cyrano-processor` (or Vauban's processor) to
write the client proxy of a `@RegisterRestClient` interface that carries a normal scope at compile; not done here.
(2026-12-20: done for every public client interface, whatever its scope at compile: BUG-20261220-03.)

## BUG-20261123-57 — The TCK script installs the branch into the shared `~/.m2`

- **Opened**: 2026-11-23
- **Status**: FIXED in `8fc6307a8`

### Symptom

`run-official-tck-mp-rest-client-4.0.sh` ran `./mvnw -ntp -pl cyrano-api,cyrano-core,cyrano-cdi-vauban -am install
-DskipTests`, then the TCK, on the default local repository, `~/.m2/repository`, which every build and session of the
machine shares. A run from a branch replaced the published Cyrano snapshot there: the other builds then resolved the
branch's jars until the next snapshot download. Same bug in the TCK scripts of Foy, Peano, Ibarra, Bodoni, Cervantes,
Dirac, Grimm, Heisenberg, Humboldt, Knock and Ravel.

### Minimal Repro

`OfficialTckScriptTest` (`cyrano-tck`, default `-Ptck` run): the script, copied next to a `mvnw` that logs its
arguments, made two Maven calls without `-Dmaven.repo.local`.

### Root Cause

The script predates the workspace rule "never install into `~/.m2` from a branch build".

### Resolution

Every Maven call of the script takes `-Dmaven.repo.local=<Cyrano folder>/.tck-repository
-Dmaven.repo.local.tail=$HOME/.m2/repository` (`TCK_LOCAL_REPOSITORY` moves the first): it installs and resolves there
first, and only reads `~/.m2`. `.tck-repository/` is git-ignored. Docs: `tck.adoc`, `AGENTS.md`, `CLAUDE.md`.

## BUG-20261127-41 — a call that gets no response tells its filters nothing; the telemetry CLIENT span never ends

- **Opened**: 2026-11-27 (Vidocq/vidocq#686; the Humboldt side is BUG-20261102-03, same cause in Cassini's client)
- **Status**: FIXED (fix/client-span-on-failed-call)

### Symptom

A REST client call that gets no response (refused connection, read timeout, I/O error, interrupt at shutdown)
produced no CLIENT span with the Telemetry extension: `HumboldtClientRequestFilter` starts the span,
`HumboldtClientResponseFilter` ends it, and Cyrano runs the response filters only when there is a response. The span
was never ended, so never exported, and the trace of the calling request showed no client call at all.

### Minimal Repro

`CyranoCallFailureListenerTest`: a client registered with a request filter that leaves a listener, to a port that
refuses the connection, or to a server that never answers with `readTimeout(200 ms)`: the call throws a
`ProcessingException`, and nothing ever told the filters.

### Root Cause

Jakarta REST gives a client filter no callback for a call that fails, and Cyrano had none of its own.

### Resolution

A request filter may leave a `java.util.function.Consumer<Throwable>` under the request property
`io.vidocq.cyrano.spi.Cyrano.CALL_FAILURE_LISTENER_PROPERTY` (`io.vidocq.rest.client.failure-listener`). Cyrano hands
it the exception of a call that ends before its response filters all ran: a request filter that throws after it, the
transport failure (synchronous, or the failed `CompletionStage`, unwrapped), or a response filter that throws. Once,
before the caller receives the exception; what the listener throws is added to it as suppressed. A call whose response
filters ran does not call it. Additive: one new constant, no signature changed; no Humboldt type in Cyrano. Humboldt's
request filter leaves a listener that ends the span in error.

**Regression tests**: `CyranoCallFailureListenerTest` (8 tests); Humboldt's `FailedClientCallSpanTest` drives Cyrano
with the Telemetry filters.

**Formerly not covered, FIXED 2026-11-27 (fix/cyrano-sse-client-span, Vidocq/vidocq#822)**: a `Publisher<T>` (SSE)
method ran no `ClientResponseFilter`, even when the stream opened, and told the listener nothing when the connection
failed, so its CLIENT span never ended. MP Rest Client 4.0 invokes response filters "when a response is received",
with no exception for SSE (*Provider Declaration*; the SSE chapter says nothing of filters, and no TCK test registers
a filter on an SSE client). `SseEventPublisher` now takes two callbacks from the invocation handler: once the response
headers arrive, before the body is read, the response filters run on a context with the status and headers and no
entity (`CyranoClientResponseContext.ofStreamed`), and the status they leave decides the stream (`>= 400` fails it); a
connection that fails before any response hands its cause, unwrapped, to the failure listener before the stream fails.
A request aborted with `abortWith` runs the response filters on the abort response. The old constructor and
`SseReturnSupport.createPublisher` overload stay. Not covered: a `Publisher` nobody subscribes to sends no request, so
a span its request filters opened never ends.

**Regression tests**: `CyranoSseResponseFiltersTest` (8 tests: filters run once before the first event while the stream
is open; error status; a filter that changes the status; refused connection tells the listener; a filter that throws;
aborted request; the two former factories); Humboldt's `SseClientSpanTest` (3 tests, one ended CLIENT span each: stream that opens, 404, refused
connection; red on the unfixed Cyrano).

## BUG-20261205-57 — `@RegisterClientHeaders` without a class fails with `IllegalAccessError`, and a `ClientHeadersFactory` receives no incoming header

- **Opened**: 2026-12-04 (Vidocq/vidocq#954)
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

1. On the module path, every call of a client annotated `@RegisterClientHeaders`, without a class, throws
   `IllegalAccessError: class …DefaultClientHeadersFactoryImpl (in module io.vidocq.cyrano.mp.rest.client.api) cannot
   access class org.eclipse.microprofile.config.ConfigProvider`.
2. The `incomingHeaders` of any `ClientHeadersFactory` is an empty map, also while a Jakarta REST request is served: no
   header can be propagated, though the specification asks for "headers from the inbound Jakarta RESTful Web Services
   request".
3. Behind 1: with the default factory, the headers of the call itself (`Accept`, `@HeaderParam`,
   `@ClientHeaderParam`) were replaced with what the factory answers, which is only what it propagates.

### Root Cause

1. The repackaged API module read no `org.eclipse.microprofile.config`, which `DefaultClientHeadersFactoryImpl` uses.
2. `CyranoInvocationHandler` passed `new MultivaluedHashMap<>()`: nothing knew the request being served.
3. The answer of a factory is the final set of headers, except that of the default one: its Javadoc says "Any headers
   present on clientOutgoingHeaders will not be returned".

### Fix

1. `requires static org.eclipse.microprofile.config` in `cyrano-mp-rest-client-api` (dependency `provided`: without
   MicroProfile Config the factory still propagates nothing).
2. `ProviderInstantiator.inboundHeaders()`, a default method that answers no header. `cyrano-cdi-vauban` implements it:
   `CyranoInboundHeadersFilter`, a standard `@Provider @PreMatching` filter, keeps the headers of each request in the
   request context, and a client reads them there. They end with the request, and a call made outside a request, or on
   a thread the request context does not follow, sees none. The map is the one of the request, so a header an
   application filter removes is not propagated. The names ignore case, as HTTP/2 sends them in lower case.
   Cassini registers every `@Provider` bean. On another Jakarta REST implementation, an `Application` that lists its
   classes has to list `CyranoInboundHeadersFilter` too, or its factories see no header.
3. The answer of the default factory is added to the headers of the call, and replaces those it names.

**Regression tests**: `ClientHeadersFactoryTest` (4, red on `IllegalAccessError`), `InboundHeadersTest` (3), one more in
`WeldPortabilityTest`, and `InboundHeadersPropagationTest` of `vidocq-runtime-it-cyrano-javamodule` (an HTTP request
served by the runtime on the module path, its header received by the called service).

## BUG-20261205-58 — `mp-rest/proxyAddress` is not read, `readTimeout` does not cover the body, `close()` leaves the `HttpClient` open

- **Opened**: 2026-12-04 (Vidocq/vidocq#954)
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

1. `<client>/mp-rest/proxyAddress=proxy.example:3128` changes nothing: the client connects to its target.
2. A server that sends its headers, then stalls, blocks the caller for ever, whatever the `readTimeout`.
3. Closing a client leaves its `HttpClient` open, with its selector thread and its connections, until it is garbage
   collected: an application that builds a client per request, or injects one in `@Dependent` scope, adds them up.

### Root Cause

1. `CyranoRestClientSyntheticCreator` reads the other keys of the specification, not this one.
2. The read timeout was the one of `HttpRequest`, which the JDK 25 cancels when the headers arrive.
3. `CyranoInvocationHandler.markClosed()` marked the client closed and never called `CyranoHttpTransport.close()`.

### Fix

1. The key is read by interface name, then by `configKey`. A value that is no `<proxyHost>:<proxyPort>` fails the
   creation of the client, with the key and the value, as an invalid `readTimeout` does.
2. `WatchedExchange` bounds the silence of the server, synchronous call or not: the wait for the headers, then the wait
   between two pieces of the body, each at most the `readTimeout`. A server that falls silent fails the call with an
   `HttpTimeoutException` and cancels the exchange; a download that keeps coming may last longer. The timeout of
   `HttpRequest` is not used any more: from JDK 26 on it covers the whole body and ends a steady download (seen on
   26.0.2). An event stream (`Publisher`) is bounded until its headers only, as before. With `followRedirects`, the wait
   for the headers now covers the whole chain of redirections, where the JDK counted each one anew.
3. `close()` calls `HttpClient.shutdown()`: calls in progress end normally, and nothing waits for them, since a client
   may be closed from the callback of one of its calls. The executor the application gave is left running. A
   sub-resource shares the HTTP client and the interceptors of its client: closing it closes itself only, and it makes
   no new call once its client is closed.

**Regression tests**: `CyranoTransportLifecycleTest` (10: four red before the fix), `ReadTimeoutTest` (7, where the
time passes when the test says so), and seven in `CyranoRestClientSyntheticCreatorTest`.

## BUG-20261205-59 — `@ApplicationScoped` on a client interface answers 500, `Failed to create client proxy`

- **Opened**: 2026-12-04 (Vidocq/vidocq#954)
- **Status**: FIXED in Vauban, by its BUG-20261205-71

### Symptom

In a packaged application, the first call through an `@Inject @RestClient` client whose interface carries
`@ApplicationScoped` fails: `Failed to create client proxy`, `module java.base does not open java.lang to module
io.vidocq.vauban.core`. The start prints `RUNTIME CODE GENERATION FALLBACK`. `@Singleton`, or no scope, works.

### Minimal Repro

A packaged application with a `@RegisterRestClient @ApplicationScoped` interface, injected in a resource; call it.

### Root Cause

The client interface is being compiled when `vauban-processor` runs the extension, so there is no `Class` to give:
`CyranoRestClientCdiExtension` registers `addBean(Object.class).type(<the interface>)`, as the CDI API has it. Vauban's
`InterceptorBeanWrapper.resolveProxyTargetClass` takes the bean class of a synthetic bean for the class to proxy, here
`java.lang.Object`, and not the interface among its types. The freeze, which writes client proxies
(`SyntheticClientProxies`), never sees this bean (BUG-20261205-60).

### Fix, in Vauban

The client proxy of a synthetic bean whose class is `Object` implements its other bean types, as the one of a producer
does, and is written at build for a bean the processor recorded.

## BUG-20261205-60 — `<client>/mp-rest/scope` has no effect in a packaged application

- **Opened**: 2026-12-04 (Vidocq/vidocq#954); reopens BUG-20261123-47
- **Status**: FIXED in Vauban, by its BUG-20261205-72

### Symptom

`-Dlab/mp-rest/scope=jakarta.enterprise.context.ApplicationScoped` on a packaged application changes nothing, with no
message. The startup report says that every extension is frozen: none runs again.

### Minimal Repro

A packaged application with a `@RegisterRestClient(configKey = "lab")` interface injected twice in a bean: the two
instances differ with the key as without it.

### Root Cause

The bean of the packaged application comes from the run of the extension in the annotation processor
(`META-INF/vauban-synthetic-metadata.properties`). `vidocq:generate` then runs the extension again to freeze it, and
hands it the beans of `vauban-beans.list` only. A client interface is no bean, so the `@Enhancement` phase that asks
`ExtensionPhase.isBuildTime()` is not called: `vauban-frozen-synthetic.properties` holds no client and the record says
the extension needs no run at start. The question it did ask in the processor is not recorded
(`VaubanProcessor` runs the phases without `ExtensionAsks.recordingInto`).

`CyranoScopeConfigAtStartTest` is green because it gives the interface to the container with `addBeanClass`.

### Fix, in Vauban

The processor records the extensions that asked and the interfaces they saw. The start runs those extensions again
with these interfaces, and what they register replaces the bean of the processor: both have the same types and
qualifiers, so keeping the two makes the injection ambiguous as soon as the scope differs.

Not done in Cyrano: the extension could find the interfaces again from the generated `ClientProxyFactory` services and
register an alternative, by reflection and at each start, for the same gap any other extension has.

---

## BUG-20261213-16 — a `@PathParam` value keeps `/` and can be `..`, so it leaves its path segment

- **Opened**: 2026-12-13
- **Status**: FIXED (fix/cyrano-param-encoding)

### Symptom

`@GET @Path("/users/{id}") User get(@PathParam("id") String id)` called with `../admin/secrets` requests
`/users/../admin/secrets`: the server resolves the dot-segment and answers `/admin/secrets`, with the credentials and
headers of the client. A `/` in a value adds segments (`x/delete`), and a value `..` alone climbs one level.

### Minimal Repro

`CyranoInvocationHandlerRequestTest.path_param_value_cannot_add_segments_or_climb_out_of_its_own` and
`path_param_value_that_is_a_dot_segment_is_refused_before_any_request`,
`path_param_value_with_a_dot_piece_between_slashes_or_backslashes_is_refused`.

### Root Cause

`CyranoInvocationHandler.isPathParamByteAllowed` kept `/` unencoded on purpose, for sub-paths, and nothing checked the
segments the values made. `URI.create` does not normalise, and the JDK `HttpClient` sends the raw path.

### Fix

A path parameter value is encoded as one segment: `/` becomes `%2F`, as Jakarta REST `UriBuilder` does for template
values. A value in which a piece between `/` or `\` (up to any `;`) is `.` or `..` throws `IllegalArgumentException`
before any request: some servers and proxies decode `%2F`, or read `\` as a separator, before they resolve
dot-segments, so `../admin` sent as `..%2Fadmin` could still climb. `..;x` is refused too, as some servers read it as
`..`, and so is a call whose values make a `.` or `..` segment with the template around them (`/.{a}` with an empty
value). A value that carried a sub-path on purpose now reaches the server as one segment with `%2F` in it.

---

## BUG-20261213-17 — a `@CookieParam` value with `;` adds cookies to the request

- **Opened**: 2026-12-13
- **Status**: FIXED (fix/cyrano-param-encoding)

### Symptom

`call(@CookieParam("session") String session)` with `abc; isAdmin=true` sends `Cookie: session=abc; isAdmin=true`:
the server reads two cookies. The same goes for a `@BeanParam` cookie field.

### Minimal Repro

`CyranoInvocationHandlerRequestTest.cookie_param_value_with_a_separator_or_control_character_is_refused_before_any_request`.

### Root Cause

`CyranoInvocationHandler.addCookieHeader` joined `name=value` pairs with `; ` and checked neither the names nor the
values.

### Fix

A cookie name must be an RFC 9110 token and a value an RFC 6265 `cookie-value` (cookie-octets, optionally between
double quotes): no `;`, `,`, `"`, `\`, space, control or non-ASCII character. Otherwise the call throws
`IllegalArgumentException` before any request. Values are not encoded: the server would not decode them.

---

## BUG-20261213-18 — with `QueryParamStyle.ARRAY_PAIRS`, every `%` of the request URI is encoded a second time

- **Opened**: 2026-12-13
- **Status**: OPEN

### Symptom

A client built with `queryParamStyle(QueryParamStyle.ARRAY_PAIRS)` and a list `@QueryParam("v")` holding `é&50%`
should send `?v[]=%C3%A9%2650%25`. It sends `?v[]=%25C3%25A9%252650%2525`, and the server reads the value
`%C3%A9%2650%25`. An escape in the path (a `@PathParam` value with a space, `%20`) is encoded again the same way as
soon as the query holds `[]`.

### Minimal Repro

```java
String raw = "http://h:1/inv/q?v[]=" + URLEncoder.encode("é&50%", StandardCharsets.UTF_8);
new URI("http", raw.substring(5), null).getRawQuery();   // v[]=%25C3%25A9%252650%2525
```

### Root Cause

`CyranoInvocationHandler.buildUri` encodes the values first, then `buildFinalUri` tries `URI.create`, which refuses
the `[` and `]` of the array keys. Its fallback `new URI(scheme, ssp, null)` quotes the characters that are not legal,
and the multi-argument `URI` constructors always quote `%`, so each escape made before becomes `%25..`.

### Fix

Not done. Encoding `[` and `]` as `%5B` / `%5D` in the array keys, or building the URI with `URI.create` once every
part is encoded, would avoid the second pass.

## BUG-20261220-03 — A client made `@ApplicationScoped` by `<client>/mp-rest/scope` gets a `java.lang.reflect.Proxy` at each start

- **Opened**: 2026-12-20
- **Status**: FIXED (fix/cyrano-client-proxies-at-build)
- **Found by**: the forge-dashboard application, whose clients take their scope from the configuration: each start
  printed `VAUBAN — RUNTIME CODE GENERATION FALLBACK`, one line per client.

### Symptom

A client interface without a scope of its own, with `<interface>/mp-rest/scope=jakarta.enterprise.context.ApplicationScoped`
in the configuration of the start: the client works, but its client proxy is a `java.lang.reflect.Proxy` the container
builds at each start (every call through reflection, no ahead-of-time run), and the start warns of the fallback.

### Minimal Repro

`vidocq-runtime-it-cyrano-javamodule`, `ClientScopeFromConfigTest`: the key set, `VidocqBootstrap` started, the
injected `GreetingClient` was `jdk.proxy2.$Proxy44`.

### Cause

The scope is read at start: `CyranoRestClientCdiExtension` asks `ExtensionPhase.isBuildTime()` so that it runs again
there (BUG-20261123-47). At compile it saw no key, so the client was `@Dependent`, and Vauban's processor wrote no
client proxy for it. A synthetic bean whose scope turns normal at start has no proxy to use, unless its interface is
listed in `@io.vidocq.vauban.api.ClientProxies`, which the brick cannot do: the interfaces are the application's.

### Fix

`cyrano-processor` lists the interface in `@ClientProxies` on the `$$CyranoClient` it writes, in the interface's
package, so Vauban's processor writes the client proxy next to it, whatever the scope at compile. Only for a public
`@RegisterRestClient` interface (Vauban's processor refuses another), and only when the module reads `vauban-api`
(another container has no use for it, and the annotation would not compile). Tests: `ClientProxiesListingTest`
(listed; not listed without `vauban-api`; in a named module, listed when it requires `vauban-api`, not
listed when it does not read it; not listed for a package-private interface) and `ClientScopeFromConfigTest`.


## BUG-20261222-53 — An IDE build of one class dropped the other client factories from `META-INF/services/io.vidocq.cyrano.spi.gen.ClientProxyFactory`

- **Date**: 2026-12-22
- **Status**: FIXED (fix/processor-incremental-services)
- **Severity**: low (the runtime still finds a factory by its name)
- **Symptom**: after a full build, an edit of one source in Eclipse or VS Code (an incremental build, over the output
  of the previous one) rewrote `META-INF/services/io.vidocq.cyrano.spi.gen.ClientProxyFactory` with the client factories of the recompiled sources only.
- **Minimal repro**: `IncrementalBuildTest.aBuildOfOneClassKeepsTheOthers` (compile two classes, then one of them again over the same output, with it on the
  class path: the file listed one).
- **Cause**: `CyranoClientProcessor` wrote the file at the last round from what this compilation generated.
- **Fix**: the file holds this compilation's entries, then those the previous file listed whose class still resolves
  and whose source class this compilation did not compile (it then decided on it). Maven deletes the file before a
  compilation, so a full build writes the same file as before. A compilation with none of the processor's annotations does not call it (javac and JDT), so an entry of a removed class stays until the next compilation that holds one; the run time then finds no class.


## BUG-20261224-79 — A `Location` header that is no URI failed every call

- **Date**: 2026-12-24
- **Symptom**: a response whose `Location` header holds a value `java.net.URI` refuses (a space, `{`, `|`) failed the call with an `IllegalArgumentException`, whatever the status and the return type: a `201 Created` whose body was never read, a `200` returning a `String`, and a `404`, which lost its `WebApplicationException`.
- **Repro**: `CyranoInvocationHandlerResponseTest.a_location_header_that_is_no_uri_does_not_fail_the_call` and `a_response_filter_reads_no_location_from_a_header_that_is_no_uri` (cyrano-core).
- **Cause**: the response the exception mappers receive is built for every answer, and `CyranoLightResponse.of` parsed the header there with `URI.create`; `CyranoClientResponseContext.getLocation` did the same.
- **Status**: FIXED — `getLocation()` answers `null` for such a value, which stays readable with `getHeaderString("Location")`.


## BUG-20261224-80 — `getStatusInfo()` answered `null` for a status Jakarta REST does not name

- **Date**: 2026-12-24
- **Symptom**: a server that answers a status outside `Response.Status` (`299`, `520` of a CDN) gave a `Response` and a `ClientResponseContext` whose `getStatusInfo()` was `null`: a filter or an exception mapper that read its family threw a `NullPointerException`, and so did `new WebApplicationException(response)`.
- **Repro**: `CyranoInvocationHandlerResponseTest.a_status_jakarta_rest_does_not_name_has_a_status_info` (cyrano-core).
- **Cause**: both used `Response.Status.fromStatusCode`, which answers `null` for a code it does not name.
- **Status**: FIXED — such a code has a `StatusType` of its own: its number, its family, and `Unknown` as reason phrase.


## BUG-20261224-72 — A `retry:` field beyond a `long` ended the event stream

- **Date**: 2026-12-24
- **Symptom**: an event stream holding `retry: 99999999999999999999` failed the `Publisher` with a `NumberFormatException`; the events of the same chunk and everything after it were lost.
- **Repro**: `SseEventParserTest.retry_beyond_a_long_is_ignored_and_does_not_end_the_stream` (cyrano-core).
- **Cause**: `SseEventParser` checked that the value is made of digits, then read it with `Long.parseLong` without bounding its length.
- **Status**: FIXED — such a value is ignored, like any other `retry:` value that cannot be used, and the stream goes on.


## BUG-20261224-73 — A parameter other than `charset` chose the charset of a response body

- **Date**: 2026-12-24
- **Symptom**: `Content-Type: text/plain; x-charset=UTF-16BE`, or a quoted value holding `charset=` (`title="a ; charset=UTF-16BE"`), decoded the body with that charset, so that a `String` or a bound object came out garbled.
- **Repro**: `BoundedStringBodyTest` (cyrano-core).
- **Cause**: `BoundedStringBody.charsetOf` took the first occurrence of the text `charset=` anywhere in the header value.
- **Status**: FIXED — the parameters are read one by one, a `;` inside a quoted value separating nothing, and only the parameter named `charset` counts.


## BUG-20261224-74 — A member of another type failed the call, or filled a private field with another number

- **Date**: 2026-12-24
- **Symptom**: with a private `int` or `long` field that has no setter, which JSON-B leaves alone and Cyrano fills from the body, `{"years":"41"}` failed the call with a `NumberFormatException`, and a number outside the range of the field was truncated into it.
- **Repro**: `CyranoInvocationHandlerResponseTest.a_member_of_another_type_leaves_a_private_field_alone` (cyrano-core).
- **Cause**: the fallback parsed the JSON text of any non-number member with `Integer.parseInt` or `Long.parseLong`, and narrowed a number with `intValue` or `longValue`.
- **Status**: FIXED — a member that is not a number within the range of the field leaves the field as it is.
