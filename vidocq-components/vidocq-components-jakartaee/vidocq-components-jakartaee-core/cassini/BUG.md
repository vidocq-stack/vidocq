# Cassini — Bug Registry

Format: one bug per dated section — short id, symptom, minimal repro, cause hypothesis, status.

---

## CASSINI-001 — APT adapter fails to compile for `ExceptionMapper<E extends Throwable>` (and bounded type-variable params)
- **Date**: 2026-06-01 — **Status**: FIXED
- **Severity**: medium (any `@Provider`/resource whose method has a bounded type-variable parameter,
  notably `ExceptionMapper<Throwable>`)
- **Surfaced by**: Arago (a diagnostic `@Provider ExceptionMapper<Throwable>`).

### Symptom
Compiling a class implementing `ExceptionMapper<Throwable>` with the cassini-processor on the
annotation-processor path failed:
`BoomMapper$$CassiniAdapter.java: incompatible types: java.lang.Object cannot be converted to java.lang.Throwable`.

### Cause
`CassiniResourceProcessor` collected the interface's abstract `toResponse(E)` (a type variable) in
addition to the concrete `toResponse(Throwable)` override. It erased the type variable `E` to
`java.lang.Object` (hardcoded in `javaTypeName`, `jvmBinaryName`, `toJvmDescriptor`), so:
1. the de-dup signature (`(Ljava/lang/Object;)…`) differed from the concrete override
   (`(Ljava/lang/Throwable;)…`), so both were emitted; and
2. the extra invoke case generated `target.toResponse((Object) args[0])`, which does not compile —
   the bean only declares `toResponse(Throwable)`.

The runtime/plugin generators (reflection-based, `RuntimeAdapterGenerator`) were unaffected: they see
the concrete `toResponse(Throwable)` override directly and filter bridge methods.

### Fix
A type variable now erases to its **leftmost bound** (`types.erasure(...)`), not to `Object`:
`E extends Throwable` → `Throwable`. The cast becomes `(Throwable) args[0]` (valid) and the interface
method's signature matches the concrete override, so it de-dups to a single invoke case. Unbounded
type variables still erase to `Object` (unchanged). Regression:
`CassiniResourceProcessorTest.processorGeneratesAdapterForExceptionMapperOfThrowable`.
REST 4.0 TCK preserved: 2535 PASS / 135 SKIP.

## CASSINI-002 — Request-remapping wrappers silently drop per-request attributes
- **Date**: 2026-06-11 — **Status**: FIXED
- **Severity**: low before M2h (latent — nothing flowed through the wrappers' attributes);
  high during M2h (3 SecurityContext TCK tests errored)
- **Surfaced by**: the M2h ThreadLocal→ScopedValue migration (auth handed over via Chappe
  per-request attributes instead of an InheritableThreadLocal).

### Symptom
After migrating `CURRENT_AUTH` to a Chappe request attribute (`cassini.auth`), the REST TCK
errored on `requestcontext.security.getSecurityContextTest` and
`securitycontext.basic.basicAuthorization{Admin,StandardUser}Test`: the resource saw an
anonymous SecurityContext although `BasicAuthHandler` had validated the credentials.

### Cause
Three anonymous `Request` wrappers (context-prefix remapping in
`VidocqCassiniDeployableContainer`, `CassiniTestHarness.ContextStrippingHandler`, and
`ChappeRuntimeDelegate`) override the path/context methods but not
`attribute(String)`/`attribute(String, Object)`. The Chappe interface defaults for those are
**no-ops** (`return null` / `return this`), so any attribute written by an upstream handler on
the wrapped request was silently dropped before reaching `ChappeHttpExchange`.

### Fix
The three wrappers now delegate both `attribute` methods to the wrapped request.
`ChappeHttpExchange.getAttribute` also falls back to the Chappe request attributes, so
upstream handlers can hand state to Cassini across the per-request virtual-thread boundary.
REST 4.0 TCK: 2535 PASS / 135 SKIP / 0 ERROR.

## CASSINI-003 — Duplicated RuntimeDelegate copies diverged (CacheControl) + quoted field lists broken
- **Date**: 2026-06-12 — **Status**: FIXED (7ff6af3 + 83db6dd)
- **Severity**: low (header-delegate edge cases; nothing user-reported)
- **Surfaced by**: the Java 25 modernization review — same duplication-divergence
  class as vauban VAU-TYP-001.

### Symptom
`ChappeRuntimeDelegate` duplicated ~630 lines of `CassiniRuntimeDelegate` (10 inner
delegate classes + 2 reflective shims) "so that cassini-chappe does not depend on
cassini-core" — a rationale that had been obsolete since the module gained a hard
`requires io.vidocq.cassini.core`. The copies had diverged:
1. core's `CacheControlDelegate` silently dropped the `public` directive
   (`case "public": break`) while the chappe copy — the one the TCK validates —
   kept it in the cache extension map. Round-tripping a `Cache-Control: public,
   max-age=60` header through core lost `public`.
2. BOTH copies tokenized `Cache-Control` with a naive `s.split(",")`, breaking
   RFC 7234 quoted field lists: `private="a,b"` parsed as a single `"a` field.

### Reproduction
```java
var hd = new CassiniRuntimeDelegate().createHeaderDelegate(CacheControl.class);
hd.fromString("public, max-age=60").getCacheExtension(); // was empty (core)
hd.fromString("private=\"a,b\"").getPrivateFields();      // was ["\"a]
```

### Fix
Core parser: quote-aware directive splitting + quoted field lists expanded into
individual names + `public`/unknown directives kept as cache extensions (chappe
behaviour). `ChappeRuntimeDelegate` now extends `CassiniRuntimeDelegate` like
`JdkHttpRuntimeDelegate` (single copy, qualified export, `opens internal.runtime`
removed). Contract pinned by `CassiniRuntimeDelegateTest`.
REST 4.0 TCK after unification: 2670 run, 0 FAIL, 0 ERR, 132 SKIP (= baseline 2538 PASS).

## CASSINI-004 — `cassini:generate` splits an automatic module's package into the application (grimm#15)
- **Date**: 2026-10-01 — **Status**: FIXED (`fix/no-split-into-automatic-module`)
- **Symptom**: with `scope=dependencies`, a dependency jar without `module-info` (Grimm's, at the time) had its adapter written into the project's output, e.g. `io/vidocq/grimm/cdi/OpenApiResource$$CassiniAdapter.class`. In a modular application that jar is an automatic module, so the package was split. Either the layer failed (`LayerInstantiationException: Package … in both module …`), or the application layer owned the package and the dependency's beans were silently lost (Grimm inactive, `/openapi` 404).
- **Minimal repro**: `GenerateAdaptersMojoTest#anAutomaticModuleDependencyFailsAModularProject`.
- **Cause**: the plugin assumed that a jar without `module-info` sits on the class path, which no longer holds once the project itself is a module.
- **Fix**: when the project's output holds a `module-info.class`, such a dependency fails the build with an actionable message: give it a `module-info` (a Vidocq artifact never ships as an automatic module), or exclude it. A class-path project keeps the old behaviour (`#aClasspathProjectStillGetsTheAdapterOfAPlainJar`).

## CASSINI-006 — `cassini-jdk-http` echoes the exception message in its 500, and sends any header the JDK accepts (cassini#58)
- **Date**: 2026-10-17 — **Status**: FIXED (`fix/58-jdk-http-500-body`)
- **Severity**: medium. A failing request sent the exception message, and any request or header value it carried, to the client.
- **Surfaced by**: the review of cassini#56.

### Symptom
`JdkHttpAdapter` caught every failure and wrote `e.getMessage()` (`java.lang.IllegalStateException: <message>` once wrapped by the future) as the body of a `text/plain` 500. Response headers were copied into the JDK `Headers` unchecked: the JDK refuses CR and LF only, so a non-Latin-1 value went out mangled.

### Repro
`JdkHttpAdapterFailureTest` (cassini-jdk-http).

### Fix
The 500 is empty, and the log line names the exception's class only, with a message-less stack trace. `ResponseHeaders.check` applies the Chappe adapter's rule (name an RFC 9110 token, value ISO-8859-1 text without control characters, not null) before anything is sent: a refused header answers 500 with a line naming the header, never its value. In streaming mode no sink is opened, which the SPI defines as falling back to buffered mode.

---

## CASSINI-005 — A response header Chappe refuses: latent streaming leak, unclear buffered 500 (cassini#56)
- **Date**: 2026-10-11 — **Status**: FIXED (`pr/ybl/cassini-56-header-leak`)
- **Severity**: medium. Buffered path: a real-world 500 with an unhelpful log. Streaming path: latent, its only producer (`Invoker`, SSE) sends constant, valid headers (`Content-Type: text/event-stream`, `Cache-Control: no-cache`).
- **Symptom**: since chappe's CHAPPE-008 fix, `Response.Builder.header(name, value)` throws `IllegalArgumentException` for a name that is not a token, or a value that is `null` or holds CR, LF, NUL, another control character or a char above `U+00FF`. A typical trigger is `Content-Disposition: attachment; filename="Отчёт-€.pdf"`.
  - Buffered mode: the exception reached the generic `catch (Throwable)` of `ChappeHttpAdapter`, which logged `Request failed: GET /…` with a stack trace and no hint of which header failed or how to fix it.
  - Streaming mode: the exception was thrown on the handler thread before `streaming.input()` was handed to Chappe. Nobody read or closed the pipe, so the thread writing the entity blocked forever once the bounded queue was full.
- **Minimal repro**: `ResponseHeaderRejectionTest` (cassini-chappe). Before the fix: 12 errors, `handle()` throws the builder's exception.
- **Cause**: `ChappeHttpAdapter` copied the JAX-RS headers into the Chappe builder with no guard.
- **Fix**: both paths build the Chappe response inside a `try/catch (RuntimeException)`. On failure, the streaming path closes `streaming.input()` (the writer's next write fails with an `IOException` and its thread ends), and both answer a bare `500` with one `ERROR` line. When a header is to blame, the line names it (escaped), never its value nor the transport's exception message, and points to RFC 8187 (`filename*=UTF-8''…`). It does not depend on chappe's validation: the tests force the failure through a package-private builder seam, and the real-chappe cases are skipped on a chappe that still accepts the value (checked with 0.3.0: 5 pass, 8 skipped).

---

## CASSINI-007 — Request properties are not shared between the contexts of a request, and the CDI request scope ends in a response filter
- **Date**: 2026-10-27 — **Status**: FIXED (cassini#116, PR #124, `fix/shared-request-properties`): `4b5d961` (the properties of a request are one store), `b8a2121` (an end-of-request action, run once the dispatch is over), `c42ee15` (the scope filters end the scope there), `38b81d4` and `abc3fbb` (the interceptors share the store; a response rendered before any request context exists no longer fails). Found while removing the per-request thread of `ChappeHttpAdapter`; the first version of the fix (`4b5d961` alone, which made the scope filters end the scope in their response filter) was reviewed on 2026-11-07 and corrected by the three commits that follow it. A second review (2026-11-07) added `85a10f9` (a 404, 405, 415 or 406 shares the request's store: the exchange is published as the current request from the start of the dispatch), `8c61c20` (an `Error` of the end-of-request action is attached as suppressed to the one in flight, or rethrown, never masking nor swallowed) and `f3fc2da` (a non-`Runnable` completion property is logged; the contract name is pinned by a test in core, `cassini-cdi` and `cassini-cdi-vauban`).
- **Severity**: high for the scope part, medium for the properties. JAX-RS conformance (a property set by a request filter must be visible to the response filters, and to the interceptors, of the same request); a request scope that was never ended on some paths (no `@PreDestroy` on `@RequestScoped` beans, the Weld request context left on the thread); and, with the first version of the fix, a request scope ended before the entity was written.
- **Symptom**: (1) every `CassiniRequestContext` had its own `properties` map, and a request builds several; the reader and writer interceptor contexts had a private map too. `CdiRequestScopeFilter` (cassini-cdi) and `VaubanRequestScopeFilter` (cassini-cdi-vauban) store a marker in the properties when they activate the scope, and ended it in their response filter only when they found it: they never found it. (2) Once the properties were shared, the response filter did end the scope, but before the entity was written: a `MessageBodyWriter`, a `WriterInterceptor` or a `StreamingOutput` that touched a `@RequestScoped` bean got a `ContextNotActiveException` (`WELD-001303` on Weld), and under the Vidocq runtime hook (`RequestContext#runInScope`) the filter ended the scope that the hook had opened. (3) A 404 or 405, an unmapped failure (500) and a stream never reached a response filter, so the scope stayed active.
- **Minimal repro**: `WeldRequestScopeLifetimeTest` (cassini-it-weld) and `FilterOnlyLifetimeTest` / `RuntimeHookLifetimeTest` (cassini-it-vauban), against the filters of `b524576`: `GET /lifetime/stream` (a `StreamingOutput` that reads a `@RequestScoped` bean) answers 500 `RequestScope is not active`; `GET /lifetime/missing` (404) and `/lifetime/boom` (500) start a request scope that never ends; under the hook the scope starts twice. For (1), `RequestPropertiesTest`.
- **Cause**: the properties belonged to the context object instead of the request; and the scope was tied to the response filters, which run before the entity is written and not on every path.
- **Fix**: the properties are one store, an exchange attribute built by the first property set (no allocation before, as `RequestPathCopiesTest` requires) and shared by the request, response and interceptor contexts (a null name asks for nothing). Its creation is not atomic: the `CassiniHttpExchange` SPI has no create-if-absent for an attribute, and the contexts of a request run one after the other on the dispatch thread (JAX-RS contexts are not thread-safe); the store is a concurrent map. The scope filters only activate the scope, and hand the request an end-of-request action through the `io.vidocq.cassini.requestCompleted` property (a `Runnable`): `DefaultCassiniHttpAdapter.dispatch` runs it in a `finally`, once the entity is written, on the thread that ran the filters, on every path (match, 404/405, mapped or unmapped failure, failed write, async response resumed elsewhere; an SSE ends with its resource method). The Vauban filter is inert when a scope is already active on the thread, so it neither activates twice nor ends a scope that is not its own; on an application server `RequestContextController#activate` answers `false` and nothing is ended. Tests: `RequestCompletionTest`, `RequestPropertiesTest`, `RequestPropertiesStoreTest` (cassini-core), `WeldRequestScopeLifetimeTest`, `FilterOnlyLifetimeTest`, `RuntimeHookLifetimeTest`; REST 4.0 TCK (2026-11-07, run in series): 2670 run, 0 failures, 131 skipped, as on `main`. The `ConcurrentHashMap`-backed attribute stores of the Chappe and JDK exchanges are what the `CassiniHttpExchange` contract promised ("thread-safe with virtual threads").
- **Not fixed here**: the scope of a streamed SSE response still ends with the resource method that opened the sink, not with the last event; a bean read from a thread the application starts itself has no scope at all, as before.
- **Corrected repro of the original symptom**: the earlier text said that `new ChappeHttpAdapter(engine)` dispatches on the calling thread when `mayStream()` is `false`; it does so only with a `Scoped` hook (`ChappeHttpAdapter`: `inline = !engine.mayStream() && scoped != Scoped.IDENTITY`). Without a hook every request has its own virtual thread, which is what hid the leak.


## CASSINI-008 — `@Context ContextResolver` injects the `Providers` and fails the invocation
- **Date**: 2026-10-27 — **Status**: FIXED 69b8dd1 (cassini#117, `fix/context-resolver-param`; found while covering the request path with unit tests)
- **Severity**: low. `ContextResolver` is not among the `@Context` types of §9.2; an application that asks for one gets a 500 instead of a clear "unsupported" error.
- **Symptom**: a resource method parameter `@Context ContextResolver<?> cr` receives the request's `CassiniProviders`, which is not a `ContextResolver`: the reflective invocation throws a `ClassCastException`, answered 500.
- **Minimal repro**: `@GET public String get(@Context ContextResolver<?> cr)`, then any request to it.
- **Cause**: `ParamExtractor` maps `ContextResolver.class` to `currentProviders()`, a copy of the `Providers` case.
- **Fix**: dropped the mapping (`ContextResolverParameterTest`), so that the parameter ends in "Unsupported @Context type" like any other type outside §9.2; or, if a `ContextResolver` is meant to be injectable, resolve it through `Providers.getContextResolver` with the parameter's generic type.

## CASSINI-009 — `UriBuilder` glues a relative path to the authority (`http://ha`)
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniUriBuilder` with unit tests)
- **Severity**: medium. Any URI built from a base without a path (`http://host`) plus a relative `path(...)`/`segment(...)` came out wrong, and so did a builder set component by component (`scheme().host().path("x")`).
- **Symptom**: `UriBuilder.fromUri("http://h").path("a").build()` gave `http://ha`; `toTemplate()` had the same defect.
- **Minimal repro**: `UriBuilder.fromUri("http://h").path("a").build().toString()` → `"http://ha"`, expected `"http://h/a"`.
- **Cause**: `path(String)` only inserts a `/` between two path parts; when the path was empty, the first relative segment was stored as is, and `assemble`/`toTemplate` appended it right after the authority. RFC 3986 §3.3: a path that follows an authority must be empty or begin with `/`.
- **Fix**: `assemble` and `toTemplate` lead a non-empty path with `/` when an authority precedes it. Regression test: `CassiniUriBuilderTest.path_after_an_authority_starts_with_a_slash`.

## CASSINI-010 — `UriBuilder` encodes a character outside the BMP as `%3F%3F`
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniUriBuilder` with unit tests)
- **Severity**: low. Any emoji or other supplementary character in a path, query, matrix or fragment value was replaced by two `?` once percent-encoded.
- **Symptom**: `UriBuilder.fromPath("/😀").build()` gave `/%3F%3F` instead of `/%F0%9F%98%80`.
- **Minimal repro**: `UriBuilder.fromPath("/").queryParam("q", "😀").build()` → `/?q=%3F%3F`.
- **Cause**: `encode` walked the string `char` by `char` and UTF-8-encoded each one alone; a lone surrogate has no UTF-8 form, so the JDK encoder substituted `?` for each half of the pair.
- **Fix**: encode a whole code point at a time (`codePointAt` / `charCount`). Regression test: `CassiniUriBuilderTest.characters_outside_the_basic_multilingual_plane_are_encoded_as_utf_8`.

## CASSINI-011 — `UriBuilder.build(...)` gives the fragment's value to the query and vice versa
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniUriBuilder` with unit tests)
- **Severity**: medium. A URI template with parameters in both its query and its fragment received its positional values swapped, silently.
- **Symptom**: `UriBuilder.fromPath("/{a}").replaceQuery("q={b}").fragment("{c}").build("1", "2", "3")` gave `/1?q=3#2`.
- **Minimal repro**: `UriBuilder.fromUri("http://h/{p}?q={v}#{f}")` (a template, parsed by `uri(String)`) `.build("1", "2", "3")` → `http://h/1?q=3#2`, expected `http://h/1?q=2#3`.
- **Cause**: `buildInternal` substituted the path, then the fragment, then the query, consuming the positional values in that order. The `UriBuilder#build` Javadoc takes them in the order the templates appear in the URI.
- **Fix**: substitute the query before the fragment. Regression test: `CassiniUriBuilderTest.build_substitutes_values_in_order_of_appearance`.

## CASSINI-012 — `UriBuilder.queryParam` / `matrixParam` encode the braces of a template
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniUriBuilder` with unit tests)
- **Severity**: medium. A template put in a query or matrix parameter could never be substituted, and its braces leaked into the built URI as `%7B…%7D`.
- **Symptom**: `UriBuilder.fromPath("/p").queryParam("q", "{v}").build("1")` gave `/p?q=%7Bv%7D` (the value `1` unused) instead of `/p?q=1`.
- **Minimal repro**: `UriBuilder.fromPath("/p").matrixParam("m", "{a}").toTemplate()` → `/p;m=%7Ba%7D`, expected `/p;m={a}`.
- **Cause**: `queryParam`, `replaceQueryParam`, `matrixParam` and `replaceMatrixParam` percent-encoded the whole name and value, braces included, while their Javadoc says both "may contain URI template parameters"; and `build*()` appended query parameter names as they were, never substituting them.
- **Fix**: those methods encode around `{name}` templates (`encodeKeepingTemplates`), and `build*()` substitutes the query parameter names before their values. Regression test: `CassiniUriBuilderTest.query_and_matrix_parameters_may_hold_templates`.

## CASSINI-013 — `Response.getStatusInfo()` drops the reason phrase of `status(int, String)` for a standard code
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniResponse` with unit tests)
- **Severity**: low. Only the response object is affected (the transports write the status code); an application or a filter reading the reason phrase back got the standard one.
- **Symptom**: `Response.status(201, "Made").build().getStatusInfo().getReasonPhrase()` returned `"Created"`.
- **Minimal repro**: as above; a non-standard code (`299`) already kept its phrase.
- **Cause**: `CassiniResponse.getStatusInfo` returned `Status.fromStatusCode(status)` whenever the code was standard, ignoring the reason given to the builder.
- **Fix**: the standard `Status` is returned only when no reason phrase, or the standard one, was given; otherwise a `StatusType` carrying the given phrase. Regression test: `CassiniResponseTest.a_custom_reason_phrase_wins_over_the_standard_one`.

## CASSINI-014 — `ContainerResponseContext`: null status info for a non-standard code, header strings bypass the header delegates
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniResponseContext` with unit tests)
- **Severity**: low to medium. A response filter calling `getStatusInfo().getFamily()` on a `299`/`599` response failed with a `NullPointerException`; a filter reading a `Date` header as a string got `Date.toString()` (local time zone, not an HTTP date).
- **Symptom**: `new CassiniResponseContext(599, …).getStatusInfo()` returned `null`; with a `Date` value in `Expires`, `getHeaderString("Expires")` returned `"Sun Nov 06 09:49:37 CET 1994"`.
- **Minimal repro**: a `ContainerResponseFilter` on a resource answering `Response.status(599)`, calling `ctx.getStatusInfo().getFamily()`.
- **Cause**: the status info came from `Response.Status.fromStatusCode`, null for an unknown code, although the Javadoc says it is never null; `getHeaderString`/`getStringHeaders` used `String.valueOf` where the Javadoc asks for the `HeaderDelegate` of the value's class.
- **Fix**: a bare `StatusType` (code, family, empty reason) for a non-standard code; header values converted through `RuntimeDelegate.createHeaderDelegate`. Regression tests: `CassiniResponseContextTest.a_non_standard_status_still_has_a_status_info`, `header_strings_go_through_the_header_delegates`.

## CASSINI-015 — `HttpHeaders.getAcceptableLanguages()` is empty without an `Accept-Language`
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniHttpHeaders` with unit tests)
- **Severity**: low. A resource picking a language with `headers.getAcceptableLanguages().get(0)` failed with an `IndexOutOfBoundsException` on a request without `Accept-Language`.
- **Symptom**: `@Context HttpHeaders h; h.getAcceptableLanguages()` returned `[]`.
- **Minimal repro**: any request without (or with a blank) `Accept-Language`.
- **Cause**: `CassiniHttpHeaders.getAcceptableLanguages` returned `List.of()`; the Javadoc asks for "a read-only list containing a single wildcard Locale instance (with language field set to "*")" (the media-type counterpart already returned `*/*`).
- **Fix**: return `List.of(Locale.of("*"))`. Regression test: `CassiniHttpHeadersTest.without_accept_language_any_language_is_acceptable`.

## CASSINI-016 — `Variant.VariantListBuilder.build()` does not reset the builder
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `CassiniRuntimeDelegate` with unit tests)
- **Severity**: low. Reusing one `VariantListBuilder` for two lists gave the second list the variants of the first.
- **Symptom**: `b.mediaTypes(TEXT_PLAIN).build()` then `b.languages(ENGLISH).build()` returned both variants the second time.
- **Minimal repro**: as above, with `Variant.VariantListBuilder b = Variant.VariantListBuilder.newInstance()`.
- **Cause**: `StubVariantListBuilder.build()` copied the accumulated list without clearing it; the Javadoc says "After this method is called the builder is reset to an empty state".
- **Fix**: clear the accumulated variants after copying them. Regression test: `CassiniRuntimeDelegateTest.variantListBuilder_is_reset_by_build`.

## CASSINI-017 — `Request.evaluatePreconditions(EntityTag)` compares `If-Match` weakly
- **Date**: 2026-10-27 — **Status**: FIXED d484eb4 (cassini#118, `fix/if-match-strong`; REST 4.0 TCK: 2670 run, 0 failures, 131 skipped). `matchesEtag` takes a `strong` flag, set for `If-Match` only (found while covering `CassiniRequest` with unit tests; not fixed: the conditional-request path deserves its own change, checked against the TCK)
- **Severity**: low. A conditional update guarded by a weak tag goes through where it should be refused (lost-update protection weakened).
- **Symptom**: `If-Match: W/"a"` against the current tag `W/"a"` (or `"a"`) meets the precondition; RFC 9110 §13.1.1 requires the strong comparison for `If-Match`, under which a weak tag never matches, so the answer must be 412.
- **Minimal repro**: `PUT` with `If-Match: W/"a"`, resource calling `request.evaluatePreconditions(new EntityTag("a", true))` → `null` (precondition met), expected a 412 builder.
- **Cause**: `CassiniRequest.matchesEtag` strips `W/` on both sides for every header ("ignore weak/strong distinction in MVP"); that is right for `If-None-Match` (weak comparison, §13.1.2) only.
- **Fix to do**: give `matchesEtag` a `strong` flag; for `If-Match`, fail when either tag is weak or the opaque values differ. Add the case to `CassiniRequestTest` and run the REST TCK.

## CASSINI-018 — The client needs a JSON-B provider for any entity that is not a `String` or a `byte[]`
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: medium. `cassini-client` depends on the JSON-B API only and the implementation comes from the application; without one, sending `Entity.text(42)` failed, although no JSON is involved.
- **Symptom**: the first entity whose value is neither a `String` nor a `byte[]` (any media type) threw `ExceptionInInitializerError`, and every later one `NoClassDefFoundError: Could not initialize class ClientEntityJsonb`. Reading a JSON body into a POJO without a provider failed the same way instead of with a `ProcessingException`.
- **Minimal repro**: no JSON-B implementation on the module path, then `client.target(url).request().post(Entity.entity(42, MediaType.TEXT_PLAIN_TYPE))`.
- **Cause**: `ClientEntityJsonb` created its default `Jsonb` in a static initialiser, run by its first use, the `isJson(mediaType)` check.
- **Fix**: the default `Jsonb` is created on the first JSON (de)serialisation; a missing provider then fails with a `ProcessingException`. Regression tests: `WithoutJsonbProviderTest`, run by the `without-jsonb` surefire execution of `cassini-client`, which leaves Champollion's JSON-B out.

## CASSINI-019 — Client responses look header names up case-sensitively: no media type, location or charset from a real server
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: medium. HTTP field names are case-insensitive (RFC 9110 §5.1), but the client kept them as the server spelled them; over HTTP/2 they are all lower case. `Response.getMediaType()`, `getLocation()`, `getLanguage()` and `getHeaderString("Content-Type")` returned `null`, and `readEntity(String.class)` ignored the `charset` of the response.
- **Symptom**: a server answering `Content-type: text/plain;charset=ISO-8859-1` (the JDK `HttpServer` spelling) with `café` in Latin-1: `getMediaType()` is `null` and the entity reads `caf�`.
- **Minimal repro**: `ClientResponseTest.response_headers_are_exposed` and `string_entity_is_decoded_with_the_charset_of_the_content_type` against the JDK `HttpServer`.
- **Cause**: `CassiniClientResponseContext` and `CassiniClientResponse` copied the headers into `MultivaluedHashMap`s and looked them up with `getFirst("Content-Type")`; only the JSON path searched the names case-insensitively.
- **Fix**: the response headers live in a map whose names compare case-insensitively, shared by the response context and the response; the unused `CassiniClientResponse.from(HttpResponse)` is removed.

## CASSINI-020 — Client `Response.readEntity` breaks its contract: closed responses stay readable, unreadable types throw `UnsupportedOperationException`
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: low. `Response.readEntity` must throw `IllegalStateException` once the response is closed and `ProcessingException` when the entity cannot be mapped to the requested type; callers catching `ProcessingException` missed the failure.
- **Symptom**: `response.close(); response.readEntity(String.class)` returned the body; `readEntity(Locale.class)` on a `text/plain` body threw `UnsupportedOperationException`. `hasEntity()` and `bufferEntity()` also ignored the close.
- **Minimal repro**: `ClientResponseTest.closed_response_cannot_be_read` and `unreadable_entity_type_fails_with_a_processing_exception`.
- **Cause**: `CassiniClientResponse.close()` set a flag nothing read; the fallback of `readEntity` threw `UnsupportedOperationException`.
- **Fix**: `readEntity`, `hasEntity` and `bufferEntity` throw `IllegalStateException` on a closed response; an unreadable type throws `ProcessingException`.

## CASSINI-021 — Typed client invocations return the body of an error response instead of throwing `WebApplicationException`
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: medium. `SyncInvoker`/`AsyncInvoker`/`Invocation` contract: a typed invocation (`get(String.class)`, `invoke(GenericType)`…) whose response status is not successful throws `WebApplicationException`; `Response.class` returns the response.
- **Symptom**: `target.request().get(String.class)` on a 404 returned the error body. The async invoker threw a bare `WebApplicationException` for statuses ≥ 400 only (a 302 was read as a success). `get(Response.class)` failed in `readEntity`.
- **Minimal repro**: `ErrorStatusTest` (a server answering the status it is asked for).
- **Cause**: the typed sync methods and `CassiniInvocation.invoke(Class)` called `readEntity` directly; `CassiniAsyncInvoker` had its own `≥ 400` check.
- **Fix**: one `readTyped` for the three paths: `Response.class` passes the response through, a status outside 2xx throws the matching subclass (`NotFoundException`, `RedirectionException`, `ServerErrorException`…), as other implementations do.

## CASSINI-022 — Async client invocations: wrapped failures, untyped callbacks, `Invocation.submit(InvocationCallback)` unsupported
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: medium. `AsyncInvoker` contract: `Future.get()` throws an `ExecutionException` whose cause is the `ProcessingException` (or `WebApplicationException`); an `InvocationCallback<T>` receives the entity read as `T` in `completed`, and the exception itself in `failed`.
- **Symptom**: a connection failure reached `Future.get()` as `RuntimeException(ProcessingException)` and `failed(...)` as a `CompletionException`; an `InvocationCallback<String>` was handed the `Response` (a `ClassCastException` in user code) and never failed on an error status; `Invocation.submit(InvocationCallback)` threw `UnsupportedOperationException`.
- **Minimal repro**: `AsyncInvokerTest.typed_callback_receives_the_entity_read_as_its_type`, `processing_failure_reaches_the_future_and_the_callback_unwrapped`; `InvocationTest.submitted_invocation_with_a_callback_completes_it`.
- **Cause**: every async helper wrapped any exception in a `RuntimeException` (the `try`-with-resources on an `AutoCloseable` forced a `catch (Exception)`), and the callback path cast the `Response` to `T`.
- **Fix**: `AsyncContextPropagator.activate` returns a `Scope` whose `close()` throws nothing, so exceptions pass through unwrapped; the callback's type argument is resolved from its class (`Response` when unresolved) and read through the same `readTyped` as the futures; `failed` gets the cause of the `CompletionException`. `Invocation.submit(...)` delegates to the async invoker.

## CASSINI-023 — Client properties: `null` does not remove, request properties never reach the filters
- **Date**: 2026-10-27 — **Status**: FIXED (found while covering `cassini-client` with unit tests)
- **Severity**: medium. `Configurable.property(name, null)` must remove the property; `Invocation.Builder.property` / `Invocation.property` set a property of the request, read by the filters through `ClientRequestContext.getProperty`.
- **Symptom**: `client.property("k", null)` left `k` among the property names, mapped to `null`. `request().property("k", "v")` was invisible to `ClientRequestContext.getProperty("k")`, and was written to the client's configuration instead, so it leaked into every later request of the client.
- **Minimal repro**: `PropertiesTest`.
- **Cause**: `CassiniClientConfiguration.putProperty` always `put`; `CassiniInvocationBuilder.property` delegated to it, and the request context started with an empty property map.
- **Fix**: `putProperty` removes on `null`; the invocation builder keeps its own properties and copies them into the request context of each invocation.

## CASSINI-024 — Client API gaps left open after the coverage pass
- **Date**: 2026-10-27 — **Status**: FIXED and merged (cassini#120, closed 2026-11-08: #125, #126, #127, #128, #129, #130, #131, #132, #133) (item 2: `scheduledExecutorService` accepted but unused, Cassini schedules nothing) (found while covering `cassini-client` with unit tests; each item is larger than a test-first fix of this pass, so the tests leave them out instead of asserting the current behaviour)
- **Severity**: low to medium, by item. None of them fails the official TCK run (2670 run, 0 failures, 131 skipped).
- **Items**:
  1. `Invocation.Builder.rx()` and `rx(Class)` throw `UnsupportedOperationException`; `rx()` is mandatory (a `CompletionStageRxInvoker`). **Fixed** (cassini#120, `fix/client-rx`): `CassiniRxInvoker` (a `CompletionStageRxInvoker` on the client's executor, virtual threads by default); `rx(Class)` returns the built-in one or asks a registered `RxInvokerProvider` (`IllegalStateException` otherwise); test `RxInvokerTest`.
  2. `ClientBuilder.executorService(...)` only backs the `HttpClient`: the async invoker always runs on its own virtual-thread executor. *Partly fixed in `fix/client-rx`*: the executor given to the builder now backs the async and reactive invocations; the `HttpClient` always runs on an internal virtual-thread executor, so a small user pool cannot starve a blocked send (test `rx_runs_on_the_executor_given_to_the_builder` uses a single-thread pool). `keyStore`, `trustStore` and `hostnameVerifier` are **fixed** in `fix/client-tls` (`HostnameVerifyingSslContext`: the verifier replaces the JDK endpoint identification and runs right after the handshake, before any application byte; tests `TlsConfigurationTest` on a local HTTPS server with a certificate generated by the test, a rejecting verifier lets no request through). `scheduledExecutorService` is accepted but not used: Cassini schedules nothing (timeouts are `HttpRequest.timeout`), so there is no work to hand it. `scheduledExecutorService`, `keyStore`, `trustStore` are ignored, and the `hostnameVerifier` is stored but never applied.
  3. `WebTarget.register(...)` / `property(...)` change the parent `Client`'s configuration; a target must get its own copy. **Fixed** (cassini#120, `fix/client-target-config`): a target, and each request of it, owns a `CassiniClientConfiguration.copy()`; `ClientBuilder.build()`/`withConfig` copy too.
  4. A registered `Feature` is never configured, and `Configuration.isEnabled(...)` is always `false`. **Fixed** (same branch): a `Feature` is configured when registered (client, builder or target) against that configuration, `isEnabled` reports it; test `TargetConfigurationTest`.
  5. Closing a `Client` only blocks new `target(...)` calls: existing targets and builders keep sending requests, `register`/`property` keep working. **Fixed** (cassini#120, `fix/client-close-semantics`): `CassiniClient.ensureOpen()` guards the client's `register`/`property`, every target (creation, request, and through the client its `register`/`property`), `Invocation.Builder` sends and the async invoker; test `ClosedClientTest`.
  6. `register(Class, int priority)` / `register(Object, int)` take the contracts from `getInterfaces()` of the class itself: a provider that inherits its interface from a superclass gets no contract. **Fixed** (cassini#120, `fix/client-register-contracts`): `CassiniClientConfiguration.contractsOf` walks the superclasses and the super-interfaces; test `RegisterContractsTest`.
  7. `ClientRequestContext.getEntityStream()` / `setEntityStream()` throw `UnsupportedOperationException`; `getCookies()`, `getDate()`, `getLanguage()` ignore the headers; the request header names are case-sensitive. `ClientResponseContext` and the client `Response` ignore `Set-Cookie`, `Date`, `Link`, `ETag`, `Allow` and `Last-Modified`. **Request side fixed** (cassini#120, `fix/client-request-context`): the request headers are a case-insensitive map, `getDate()` / `getLanguage()` / `getCookies()` read the `Date` / `Content-Language` / `Cookie` headers, `getEntityStream()` / `setEntityStream()` give filters the stream the entity is written through (a streamed entity too); test `RequestContextTest`. **Response side fixed** (`fix/client-response-headers`): the client `Response` and the `ClientResponseContext` derive `Set-Cookie` (`NewCookie`), `Date`, `Last-Modified`, `ETag`, `Allow` and `Link` (`getLinks`/`hasLink`/`getLink`/`getLinkBuilder`) from the headers, the context after the filters have changed them; test `ResponseHeadersTest`. Relative links are not resolved against the request URI.
  8. Several cookies are joined into one `Cookie` header with `", "`; RFC 6265 §5.4 uses `"; "`. **Fixed b0d772b** (cassini#120, `fix/client-cookie-separator`).
  9. An `InputStream` entity is sent through its `toString()` (or, with a JSON media type, serialised by JSON-B as an object). The same defect hit `Reader` (sent as `{}`), `StreamingOutput` (`{}`) and `File` (`StackOverflowError` in JSON-B). **Fixed** (cassini#120, `fix/client-inputstream-entity`): the four standard entity types of Jakarta REST 4.0 §4.2.4 are written as their content whatever the media type; an `InputStream` and a `File` are streamed to the `HttpClient`, not buffered. Test: `StreamEntityTest` (6 cases, all red before the fix).
- **Minimal repro**: per item, through `ClientBuilder.newClient()` against `RecordingServer` (cassini-client tests).

## CASSINI-025 — An annotation value with a newline or another control character breaks the APT-generated adapter
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: low. A resource or application whose annotation value carries a control character failed to compile under `cassini-processor` (a ` ` / ` ` would have been carried raw into the generated source).
- **Symptom**: `@DefaultValue("a\nb")` (or the same value in `@ApplicationPath`, `@Path`, `@QueryParam`, `@Produces`...) made javac fail on the generated `$$CassiniAdapter` / `$$CassiniApplication` with `unclosed string literal`.
- **Minimal repro**: `@Path("/ctl") class R { @QueryParam("q") @DefaultValue("a\nb") public String q; @GET public String get() { return q; } }` compiled with `cassini-processor` on the processor path.
- **Cause**: `CassiniResourceProcessor.escapeString` escaped only `\` and `"` when rendering values into generated string literals. The Maven-plugin and runtime generators write Class-File constants directly and are not affected.
- **Fix**: escape `\n`, `\r`, `\t`, `\b`, `\f` by name and any other character below 0x20, 0x7f, U+2028 and U+2029 as a Unicode escape, like grimm/dirac `lit` and foy `literal`. Regression test: `CassiniResourceProcessorTest.controlCharactersInAnnotationValuesSurviveTheGeneratedSource`.

## CASSINI-026 — A multipart part whose `filename` comes before `name` gets the file name as its name
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: medium. RFC 7578 does not order the `Content-Disposition` parameters; a client that writes `filename` first had every file part delivered under the wrong name (an `@FormParam` lookup by name then missed it).
- **Symptom**: `Content-Disposition: form-data; filename="photo.png"; name="upload"` was read as a part named `photo.png`.
- **Minimal repro**: `MultipartFormDataProvider.readFrom` on a body with the header above (boundary `XyZ`).
- **Cause**: `MultipartFormDataProvider.paramValue` looked up `name=` with a plain `indexOf`, which matched inside `filename=`.
- **Fix**: a parameter only matches at the start of the header value or after a `;`. Regression test: `MultipartFormDataProviderTest.theNameIsFoundWhenTheFileNameComesFirst`.

## CASSINI-027 — `EntityPart.Builder` departs from its contract
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: low. The official TCK does not exercise these cases (2670 run, 0 failures, 131 skipped before and after).
- **Symptom**: four departures from the `jakarta.ws.rs.core.EntityPart.Builder` Javadoc: (1) `mediaType(TEXT_PLAIN).fileName("a.txt")` built an `application/octet-stream` part, while octet-stream is only the default "if not otherwise specified"; (2) `mediaType(null)`, `headers(null)`, `header(null, …)`, `fileName(null)`, `content(null, stream)` were accepted instead of throwing `IllegalArgumentException`; (3) `header(name, …)` appended to the previous values instead of replacing them; (4) `build()` without content returned an empty part instead of throwing `IllegalStateException`.
- **Minimal repro**: `EntityPart.withName("p").mediaType(MediaType.TEXT_PLAIN_TYPE).fileName("a.txt").content("x").build().getMediaType()` gives `application/octet-stream`.
- **Cause**: `CassiniEntityPartBuilder` stored `text/plain` as an initial value and overwrote it when a file name was set, delegated `header` to `MultivaluedMap.add`, and had no argument or content checks.
- **Fix**: the media type is resolved at `build()` (the explicit one, else octet-stream with a file name, else text/plain); null arguments throw `IllegalArgumentException`; `header` replaces, `headers` calls it per entry; `build()` without content throws `IllegalStateException`. Regression tests: `CassiniEntityPartTest.anExplicitTextPlainMediaTypeSurvivesAFileName`, `nullArgumentsAreRejected`, `aHeaderReplacesTheValuesOfAPreviousOneOfTheSameName`, `buildingAPartWithoutContentIsAnIllegalState`.

## CASSINI-028 — A `CassiniStack` built from an `Application` hides it from its requests
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: medium. Affects every stack built through `CassiniStack.builder().application(app)`, among them the SE bootstrap (`ChappeRuntimeDelegate`). The official TCK deploys through `CassiniTestHarness`, which seeds the application itself, so it did not see it.
- **Symptom**: (1) `@Context Application` in a resource was a bare `new Application()` instead of the deployed one; (2) `UriInfo.getMatchedResourceTemplate()` left out the `@ApplicationPath` (`/r/{id}` instead of `/shop/r/{id}`); once the application was seeded, (3) `@ApplicationPath("/")` gave `//r/{id}`.
- **Minimal repro**: `new CassiniStackBuilderImpl().application(new ShopApplication()).build()` (`@ApplicationPath("shop/")`) and `GET /r/7` on a resource returning `uriInfo.getMatchedResourceTemplate()`.
- **Cause**: `CassiniStackBuilderImpl.build()` never called `Invoker.setApplication`, so the request scope carried no application; `CassiniUriInfo.getMatchedResourceTemplate` kept the trailing `/` of a root application path.
- **Fix**: the builder seeds the invoker with its application; a trailing `/` of the application path is always dropped. Regression tests: `UriInfoTest.theMatchedTemplateStartsWithTheApplicationPath`, `UriInfoTest.contextApplicationIsTheApplicationOfTheStack`.

## CASSINI-029 — `UriInfo` decodes `+` as a space and keeps matrix parameters inside the path segments
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: low to medium. `@PathParam PathSegment` injection was right (`ParamValueConverter.parsePathSegment`); only `UriInfo` was affected.
- **Symptom**: (1) `UriInfo.getPath()` of `/a+b%20c` was `a b c` instead of `a+b c` (and so were `getPathSegments()` and `getMatchedURIs()`); (2) `getPathSegments()` of `/cars;color=red/x` gave a first segment whose path was `cars;color=red` and whose matrix parameters were empty.
- **Minimal repro**: `new CassiniUriInfo(InMemoryExchange.get("/cars;color=red/x"), "", Map.of()).getPathSegments().get(0).getPath()`.
- **Cause**: `CassiniUriInfo` decoded paths with `URLDecoder`, a form decoder that turns `+` into a space, and built each segment from the decoded text without parsing its matrix parameters (a stub `SimpleSegment` with an empty map).
- **Fix**: path decoding only decodes escaped octets (`+` is kept, as `getPathParameters` already did); segments are split on the raw path, parsed with `ParamValueConverter.parsePathSegment`, then decoded part by part. Regression tests: `UriInfoTest.aPlusSignInThePathIsKeptByTheDecoding`, `UriInfoTest.pathSegmentsSeparateTheirMatrixParameters`.

## CASSINI-030 — `SseBroadcaster.close(false)` closes the sinks, and a closed broadcaster keeps accepting calls
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: low. An application that hands its sinks over to another broadcaster lost them on `close(false)`.
- **Symptom**: (1) `close(false)` closed every registered `SseEventSink`; (2) once closed, `broadcast`, `onClose` and `onError` were silently accepted instead of throwing `IllegalStateException`; (3) a second `close()` ran the close listeners again over the (empty) sink list — harmless, but not "no effect".
- **Minimal repro**: `var b = new CassiniSse().newBroadcaster(); b.register(sink); b.close(false); sink.isClosed()` is `true`.
- **Cause**: `CassiniSseBroadcaster.close(boolean)` delegated to `close()` whatever the flag, and only `register` checked the closed state.
- **Fix**: `close()` is `close(true)`; the sinks are closed only when cascading; the first close wins (`AtomicBoolean`) and every other method throws `IllegalStateException` afterwards, as the `SseBroadcaster` Javadoc specifies. Regression tests: `SseTest.aNonCascadingCloseLeavesTheSinksOpen`, `SseTest.aClosedBroadcasterRefusesEveryOtherCallAndIgnoresAnotherClose`.

## CASSINI-031 — `UriInfo.relativize` ignores its specified algorithm, and the filter's `UriInfo` view keeps the query in the absolute path
- **Date**: 2026-10-28 — **Status**: FIXED
- **Severity**: low. Neither case is reached by the official TCK.
- **Symptom**: (1) with base `http://example.com:8080/app/root/` and request `…/app/root/a/b/c/resource.html`, `uriInfo.relativize(URI.create("a/b/c/d/file.txt"))` returned `a/b/c/d/file.txt` instead of `d/file.txt` (the first example of the Javadoc); (2) after `ContainerRequestContext.setRequestUri(base, "…/items/9?x=1")`, `getUriInfo().getAbsolutePath()` kept `?x=1` and `getMatchedResourceTemplate()` was always `""`.
- **Minimal repro**: `new CassiniUriInfo(InMemoryExchange.get("example.com:8080", "/app/root/a/b/c/resource.html"), "/app/root", Map.of()).relativize(URI.create("a/b/c/d/file.txt"))`.
- **Cause**: `CassiniUriInfo.relativize` called `URI.relativize` on the request URI itself, without resolving a relative argument first and against the request's file rather than its directory; `CassiniRequestContext.MutableUriInfoView` returned the request URI as the absolute path and a constant template.
- **Fix**: `relativize` resolves a relative URI against the base URI, then relativizes it against the request URI's directory (the resolved URI is returned when they share no prefix); the view drops the query and fragment from the absolute path and delegates the matched template. Regression tests: `UriInfoTest.relativizeFollowsTheExamplesOfTheSpecification`, `CassiniRequestContextTest.theChangedUriInfoKeepsTheAbsolutePathAndTheMatchedTemplate`.

## CASSINI-032 — A generated adapter called another resource method than the one matched, after a generic override
- **Date**: 2026-10-29 — **Status**: FIXED
- **Severity**: high for an application whose adapters are `ServiceLoader` providers (the module-path, zero-export setup of `cassini-examples-jdkhttp`): the request ran another method of the resource. Not reached by the official TCK, whose adapters are not providers.
- **Symptom**: a resource `Generic extends Base<String>` overriding `get(String)` and declaring `put(String)`: the `PUT` request ran `get`. A resource inheriting a public method from a package-private superclass had that method called reflectively on every request.
- **Minimal repro**: `GeneratedAdapterMethodIdsTest` (cassini-core), route `SERVICE`: `id 1 of Generic.put(String) called another method ==> expected: <put:x> but was: <get:x>`.
- **Cause**: two copies of the method numbering. The processor's adapter numbers the methods it walks up the hierarchy, keeping the erased `Base.get(Object)` next to the override; for a `ServiceLoader` provider the registry numbered them again with `RuntimeAdapterGenerator.collectMethods` (`getMethods()`, bridges dropped), so every id after the extra method was shifted. The run-time numbering also dropped the bridge that is the only public form of a method inherited from a package-private class. An adapter found by `Class.forName` (processor or Maven plugin) got no ids at all: every call was reflective.
- **Fix**: each adapter states which method each id calls (`ResourceAdapter.methodKeys()`, name plus JVM parameter descriptor, emitted by the processor and by `RuntimeAdapterGenerator`, so by the Maven plugin too); `AdapterRegistry` reads the ids from it on every route, and numbers them itself only for a provider generated before this change. `collectMethods` keeps a bridge no other method of the same parameters stands for. Regression test: `GeneratedAdapterMethodIdsTest` (generic override and package-private superclass, through a provider, an adapter found by name, and one generated at run time).

## CASSINI-033 — An abstract resource, or an inner one, gets an adapter that calls `new` on it
- **Date**: 2026-10-29 — **Status**: FIXED
- **Severity**: medium. An abstract `@Path` class made the application fail to compile under the annotation processor; at run time the generated adapter threw `InstantiationError` instead of falling back.
- **Symptom**: (1) with the processor, `@Path("/abstract") public abstract class Abstract { … }` failed with `Abstract is abstract; cannot be instantiated` in the generated `Abstract$$CassiniAdapter`; an inner (non-static) `@Path` class failed the same way, `new Outer.Inner()` needing an enclosing instance; (2) the runtime generator (and so the Maven plugin) emitted `new` for an abstract class, and `newInstance()` threw `InstantiationError` rather than `UnsupportedOperationException`, the signal callers fall back on.
- **Minimal repro**: `RuntimeAdapterGenerator.generate(AbstractResource.class)`, then `newInstance()` on the adapter.
- **Cause**: both `hasAccessibleNoArgCtor` checked only the constructor's visibility, not whether the class can be instantiated at all.
- **Fix**: the processor's check also returns `false` for an abstract type and for a non-static member type; the runtime one for an abstract class (an inner class already has no no-arg constructor). Such adapters inherit the default `newInstance()`. Regression tests: `CassiniResourceProcessorTest.anAbstractResourceCompilesAndGetsNoNewInstance`, `CassiniResourceProcessorTest.anInnerResourceCompilesAndGetsNoNewInstance`, `RuntimeAdapterGeneratorTest.anAbstractResourceGetsNoNewInstance`.

## CASSINI-034 — The Maven plugin keeps the adapter of a previous build
- **Date**: 2026-10-29 — **Status**: FIXED
- **Severity**: medium. Only a build without `clean` is affected, but the result is silent: the application runs with an adapter of an older version of its resource.
- **Symptom**: `cassini:generate` skipped every resource whose `$$CassiniAdapter.class` already existed. Built again after a change to the resource, the project kept the adapter of the previous build: a new `@Context` or `@*Param` field was not injected by it, and a new or changed method had no id (reflective dispatch).
- **Minimal repro**: run the goal on a `target/classes` that already holds an adapter for the resource (`GenerateAdaptersMojoExecuteTest.aSecondRunReplacesTheAdapterItGeneratedBefore`).
- **Cause**: `GenerateAdaptersMojo.writeAdapter` returned on `dest.exists()`, to leave the annotation processor's adapter in place, without telling it from one the goal itself wrote.
- **Fix**: the goal keeps only an adapter javac compiled from the processor's source (it carries a `SourceFile` attribute, and javac regenerates it with its resource); it writes its own again on every run. Regression tests: `GenerateAdaptersMojoExecuteTest.aSecondRunReplacesTheAdapterItGeneratedBefore`, `anAdapterCompiledFromTheProcessorsSourceIsKept`.

## CASSINI-035 — A method that inherits its JAX-RS annotations is lost or loses its parameters, depending on how the routes are built
- **Date**: 2026-10-29 — **Status**: FIXED
- **Severity**: high. §3.6 inheritance (an implementation of an annotated interface, a common way to share a REST contract) answered 404 or ran without its parameters, and each way of building the routes failed differently.
- **Symptom**: with `interface Api { @GET @Path("{id}") String get(@PathParam("id") String id); }` and `@Path("/r") class R implements Api { public String get(String id) … }`:
  - **annotation processor**: `GET /r/7` answered 404, the processor reading the annotations of the implementation only;
  - **Maven plugin** (`RuntimeRoutesGenerator`): the route existed, but `id` did not receive the path segment (`interface:` instead of `interface:7`): `RouteRegistry` resolved the table's method on the resource class, whose parameters carry no `@PathParam`; and a method inherited without being overridden was not found by `getDeclaredMethod`, which sent the whole class back to the scanner with a warning;
  - **scanner**: annotations were looked up on the direct interfaces only, so a method of a superinterface or of a superclass's interface answered 404;
  - a locator, or a resource method of the class a locator returns at run time, inherited none (`DynamicLocatorDispatch` and `RuntimeRoutesGenerator.hasSubResourceLocators` read `Method.getAnnotation` on the implementation).
- **Minimal repro**: `InheritedResourceMethodsTest`, through each of the three route sources.
- **Cause**: four copies of the rule choosing a class's resource methods, three without §3.6 or with only part of it.
- **Fix**: one rule, `ResourceScanner.resourceMethods`/`annotatedMethod` (its own annotations when the method or a parameter has any, else those of the overridden method, superclasses first, then every interface at any depth), used by the scanner, the run-time locator dispatch, the route generator and `RouteRegistry` (which now resolves the table's method with `getMethod`, inherited ones included). The processor applies the same rule on the language model. Regression tests: `InheritedResourceMethodsTest`.

## CASSINI-036 — A provider without `@Context` field gets an adapter generated at run time on the first request
- **Date**: 2026-10-30 — **Status**: FIXED
- **Severity**: medium. No wrong answer, but the ecosystem rule (generate at build time, never at run time) is broken on the first request of almost every application, the first request pays a Class-File generation, and the path has no ahead-of-time equivalent. Reported by the vidocq-benchmarks session (cassini#100).
- **Symptom**: the first JSON request logs `CASSINI — RUNTIME CODE GENERATION FALLBACK … io.vidocq.cassini.internal.json.CassiniJsonbReaderWriter`, and the warning tells the application to add `cassini-processor`, which cannot help: the class is Cassini's own. The filters of other bricks built without the processor (Humboldt, Cervantes, the CDI request-scope filters) take the same path.
- **Minimal repro**: `ProviderContextInjectionTest`: a JSON resource whose adapter comes from the build, plus a post-matching filter without `@Context`; two requests generated two adapters at run time.
- **Cause**: `Invoker.injectProviderContexts` looked an adapter up for every reader, writer and post-matching filter it injects `@Context` fields into, and skipped only the `MessageBodyRegistry$` built-ins.
- **Fix**: a provider whose class declares no injectable field (`InjectableFields.declaredBy`, read once per class, as for resources) is not injected and gets no adapter. A provider with `@Context` fields keeps its build-time adapter, or the run-time one as before (cassini#100, option 3, still open).

## CASSINI-037 — The `@Context` fields of a response filter are not injected
- **Date**: 2026-10-30 — **Status**: FIXED c423a55 (cassini#119, `fix/response-filter-context`; `ProviderContextInjectionTest`). `ResponsePipeline` now calls `injectProviderContexts` before each response filter
- **Severity**: to assess (§9.2: the `@Context` fields of every provider are injected).
- **Symptom**: a `ContainerResponseFilter` with `@Context private UriInfo uriInfo` sees `null` in `filter(request, response)`, on the in-memory stack. Post-matching request filters, readers and writers are injected (`Invoker.injectProviderContexts`); response filters do not go through it.
- **Minimal repro**: a response filter putting `uriInfo == null ? "none" : uriInfo.getPath()` in a header answers `none` (found while writing `ProviderContextInjectionTest`).
- **Cause hypothesis**: `injectProviderContexts` is called for post-matching filters (`Invoker`) and message body providers (`ResponsePipeline`), not for response filters. To check against the TCK, which may cover it through CDI-managed filters.

## CASSINI-038 — The default scopes are logged at INFO at every build of an application
- **Date**: 2026-10-30 — **Status**: FIXED (fix/build-noise-26)
- **Severity**: low (build noise)
- **Symptom**: Vauban runs `CassiniScopeExtension` when an application compiles, and each resource or provider
  without a scope printed an INFO line: `@Path class … has no CDI scope, defaulting to @RequestScoped`,
  `@Provider class … has no CDI scope, defaulting to @Dependent` (vidocq BUG-20261030-26).
- **Cause**: these are the specification's defaults, logged at INFO.
- **Fix**: logged at DEBUG. Regression test: `CassiniScopeExtensionTest.theDefaultScopesAreSaidAtDebugLevel`.

## CASSINI-039 — Every request re-reads its resource method's annotations and converts parameters by reflection
- **Date**: 2026-11-02 — **Status**: FIXED (fix/reflection-per-request)
- **Severity**: medium (reflection on the request path of a Vidocq application)
- **Symptom**: the Vidocq reflection audit (tracing agent on a multi-extension application) shows, at every request,
  `getAnnotation(@Encoded)` on the resource method and its class (`ParamExtractor.resolve`), `getAnnotations()` and
  `getGenericReturnType()` on the method (`ResponsePipeline`), and `Method.invoke` / `Constructor.newInstance` for a
  parameter converted through its `valueOf` / `fromString` / `String` constructor (`ParamValueConverter`).
- **Cause**: these values never change but were read again for each request; the converter factory, resolved once
  per type, still called the factory by reflection.
- **Fix**: `MethodParameters` (already cached per method) holds `encoded()`, `annotations()` and
  `genericReturnType()`; the class-level `@Encoded` is cached in a `ClassValue`; the arrays handed to writers and
  filters are copies. The converter calls a `MethodHandle` resolved once (Cassini reads the type's module first, as
  reflection did implicitly), and falls back to the reflective call only when the handle cannot be resolved.
  Regression test: `PerRequestReflectionTest` (red first); cassini-core 531 tests; official REST TCK 2670 run,
  0 failures, 131 skipped.

## CASSINI-040 — Every provider is read by reflection at startup, even when `cassini-processor` ran on it
- **Date**: 2026-11-02 — **Status**: FIXED (feat/provider-descriptors)
- **Severity**: low (startup reflection in the standard Vidocq path; no wrong answer)
- **Symptom**: the Vidocq reflection audit shows, at startup, `getAnnotation(@Priority / @PreMatching / @Produces /
  @Consumes / @ConstrainedTo)`, `getAnnotations()` for name bindings and `getGenericInterfaces()` for the type
  argument of every filter, interceptor, reader, writer, exception mapper, context resolver and param converter
  provider (`FilterEntry`, `FilterRegistry`, `MessageBodyRegistry`, `ExceptionMapperRegistry`, `CassiniProviders`), and
  `ResponsePipeline.producedMediaType` reads the writer's `@Produces` on every response without a content type.
  Resources had build-time adapters; providers had nothing.
- **Fix**: `cassini-processor` generates a `<provider>$$CassiniProvider` (`io.vidocq.cassini.spi.gen.ProviderDescriptor`,
  listed in `META-INF/services`) holding what those sites read: priority, media types, pre-matching, constraint, name
  bindings and the plain-class type arguments of the provider interfaces the class implements itself. Each site asks
  `ProviderDescriptors.of(class)` first (found by type through the `ServiceLoader` of the class's layer, or of its class
  loader outside a named module, cached in a `ClassValue`) and keeps its reflective reading, unchanged, when there is
  no descriptor (Weld, Open Liberty, a class built without the processor, a provider registered by hand). The adapter
  lookup also asks the layer of the resource class before `Class.forName`. Tests: `ProviderDescriptorsTest` (5 red
  before the wiring, 2 fallback tests green both ways), `CassiniResourceProcessorTest.aProviderGetsADescriptorOfWhatCassiniReadsOnIt`.
- **Limit**: a brick on the boot module path (Humboldt, Cervantes, ...) needs `provides
  io.vidocq.cassini.spi.gen.ProviderDescriptor with ...` in its `module-info.java` for the descriptors to be found;
  until then it keeps the reflective reading. With it, the audit application reads 18 fewer annotations for Humboldt's
  three filters alone.

## CASSINI-041 — Sub-resource locators and `@BeanParam` classes run on run-time adapters or reflection
- **Date**: 2026-11-02 — **Status**: FIXED (feat/build-time-subresources)
- **Severity**: low (run-time code generation and per-request reflection in the standard Vidocq path; no wrong answer)
- **Symptom**: every request through a sub-resource locator called it with `Method.invoke` (`Invoker.walkLocators`,
  `DynamicLocatorDispatch.walkLocators`); a `@BeanParam` method parameter was created with
  `getDeclaredConstructor().newInstance()` and filled by `FieldInjector` on every request; the sub-resource classes
  and `@BeanParam` classes, which carry neither `@Path` nor `@Provider`, got their adapter from the Class-File
  generator at run time, with the `RUNTIME CODE GENERATION FALLBACK` warning.
- **Fix**: `cassini-processor` also generates the adapter of each class of the build a processed class reaches: the
  types of its `@BeanParam` fields and parameters and the declared return types of its locators, transitively. A
  locator is called through the adapter of the class that declares it when that adapter numbers it, by
  `Method.invoke` otherwise; a `@BeanParam` parameter whose class has a build-time adapter is created and filled
  through it, by reflection otherwise. Tests: `LocatorDispatchTest` (red first for the locator and the bean
  parameter; the bean without build-time adapter keeps the reflective path),
  `CassiniResourceProcessorTest.theBeanParamAndSubResourceClassesAResourceReachesGetTheirAdapter`.

## CASSINI-042 — Generated routes still resolve their methods by name and scan annotations at startup
- **Date**: 2026-11-02 — **Status**: FIXED (feat/startup-from-build-data)
- **Severity**: low (startup reflection in the standard Vidocq path; no wrong answer)
- **Symptom**: the Vidocq reflection audit shows, for every route a `$$CassiniRoutes` describes, `Class.forName` for
  each parameter type (`RouteRegistry.resolveType`), `getMethod`, then `ResourceScanner.annotatedMethod`, whose
  `hasJaxrsAnnotation` reads the annotations of the method and of its parameters (46 annotation parsings on the
  audit application).
- **Fix**: `RouteDescriptor` carries two more components the processor fills: the parameter types as class literals
  and the class whose declaration of the method carries its annotations (§3.6). `RouteRegistry.resolveMethod` then
  calls one `getDeclaredMethod` on that class. A descriptor without them (a route generated by an older
  processor, a type the generated class cannot name, a generic supertype erasing differently) is resolved by name
  and scanned, as before; the 8-argument constructor stays for older generated classes. Tests:
  `RouteMethodResolutionTest` (red first), `CassiniResourceProcessorTest.aGeneratedRouteNamesItsParameterTypesAndItsAnnotatedClass`.

## CASSINI-043 — The Vauban bean provider reads two annotations of every bean by reflection at startup
- **Date**: 2026-11-02 — **Status**: FIXED (feat/beans-from-index, with vauban `VaubanContainer.indexedAnnotationNames`)
- **Severity**: low (startup reflection in the standard Vidocq path; no wrong answer)
- **Symptom**: `VaubanBeanProvider.getResourceClasses` calls `isAnnotationPresent(@Path)` and
  `isAnnotationPresent(@Provider)` on the class of every bean of the deployment: 300 + 300 reflective calls on the
  audit application, for 4 resources and 6 providers.
- **Fix**: the annotations come from the deployment's index, which Vauban built from the class files
  (`VaubanContainer.indexedAnnotationNames`). A class the index does not know is read by reflection, as before.
  Tests: `ResourceClassesFromIndexTest`. Audit application: 600 reflective calls at startup → 0.
  `cassini-cdi-vauban` also runs `cassini-processor` and provides the descriptor of `VaubanRequestScopeFilter`
  (`ProviderDescriptorProvidesTest`): with Cervantes and Humboldt shipping theirs, `FilterEntry` reads no annotation
  by reflection on the audit application (80 → 0).

## CASSINI-044 — A hot reload keeps the previous application layers reachable through the default JSON-B instances
- **Date**: 2026-11-02 — **Status**: FIXED (fix/layer-leaks-cassini)
- **Severity**: medium in `vidocq dev` (about 0.8 MB of heap per hot reload, every discarded layer retained); none
  in production
- **Symptom**: the static audit of vidocq-workspace#40 (item 25): 15 hot reloads of the audit application left 16
  live `VaubanClassLoader`s instead of one. The heap dump showed `CassiniJsonbReaderWriter.DefaultJsonb.INSTANCE`, a
  JVM-wide static, holding a Champollion `Jsonb` whose index lists the generated JSON-B bindings of the first layer
  (it is built by the first JSON request, under that layer's context class loader). `ClientEntityJsonb.DEFAULT` of
  `cassini-client` did the same. The route and adapter caches were already reset by `CassiniMaintenance`.
- **Repro**: `CassiniMaintenanceLayerLeakTest` (a layer whose generated binding wrote an entity is collectable once
  `resetDiscoveryCaches()` ran; it failed before the fix) and `ClientEntityJsonbResetTest`.
- **Fix**: the default instance of the built-in reader/writer is an `AtomicReference` that
  `CassiniMaintenance.resetDiscoveryCaches()` clears (the Vidocq Cassini extension already calls it when a layer
  stops); `cassini-client` registers its own reset through the new `CassiniMaintenance.onReset(Runnable)`. The next
  JSON request builds a `Jsonb` for the layer then current. Champollion's later-layer lookup (champollion#82) stays
  as a safety net, and the reflective paths are unchanged.

## CASSINI-045 — The server reads request header names case-sensitively: `authorization` in lower case gets a 401
- **Date**: 2026-11-13 — **Status**: FIXED (fix/request-headers-case-insensitive)
- **Severity**: high. HTTP field names are case-insensitive (RFC 9110 §5.1), and HTTP/2 sends them all in lower case;
  a filter looking up `Authorization` missed an `authorization` header, so a token sent that way was never read.
- **Symptom**: the tutorial replay (Vidocq): `curl -H "authorization: Bearer $T"` on a resource Cervantes protects
  answers 401, `-H "Authorization: Bearer $T"` answers 200; Cervantes' `JwtAuthenticationFilter` reads the token with
  `ContainerRequestContext#getHeaderString(AUTHORIZATION)`. `HttpHeaders#getHeaderString` was right (it asks the
  exchange by name); `ContainerRequestContext#getHeaderString`, `#getHeaders`, `HttpHeaders#getRequestHeaders` and
  the headers handed to a `MessageBodyReader` were not.
- **Minimal repro**: `CassiniRequestContextTest.headerNamesAreCaseInsensitiveWhateverCaseTheClientSent`,
  `CassiniHttpHeadersTest.request_headers_are_read_case_insensitively` (`getRequestHeaders().get("x-a")`) and
  `CassiniResponseContextTest.header_strings_are_read_case_insensitively`, red before the fix.
- **Cause**: `CassiniRequestContext`, `CassiniHttpHeaders.getRequestHeaders` and `MessageBodyRegistry.adaptExchangeHeaders`
  each copied the exchange headers into a `MultivaluedHashMap`, keyed by the spelling the client sent. On the response
  side, `CassiniResponseContext.getHeaderString` and `getStringHeaders` did the same, while its `containsHeaderString`
  already ignored the case. The client side had the same flaw (CASSINI-019).
- **Fix**: `HeaderMaps` builds the request header maps over a `TreeMap` ordered by `String.CASE_INSENSITIVE_ORDER`,
  as `cassini-client` does; the three copies use it, and the response context looks a header up ignoring the case.

## CASSINI-046 — An unmapped exception answers a 500 whose body is the exception's message
- **Date**: 2026-11-14 — **Status**: FIXED (fix/unmapped-error-body)
- **Severity**: high. Information disclosure (CWE-209): any failure no `ExceptionMapper` handles sent its message to
  the client, in every mode; a persistence error carries SQL text and the values of the request.
- **Symptom**: the tutorial replay (Vidocq, 0.4.0-SNAPSHOT, `prod` mode): a resource method throwing
  `new AssertionError("boom from a handler")` answers `500` with the body `java.lang.AssertionError: boom from a
  handler`; a duplicate insert answers `500` with `EntityExistsException: ERROR: duplicate key value violates unique
  constraint "books_isbn_key"` and the SQL detail `Key (isbn)=(9780321349606) already exists.` The failure was logged
  at `ERROR` (`Cassini dispatch error`), as it should be.
- **Minimal repro**: `UnmappedFailureResponseTest` (cassini-core): an unmapped `RuntimeException`, an `Error` and a
  checked exception thrown by a resource method, an `AsyncResponse` resumed with an exception or an `Error`, a failed
  `CompletionStage`, a `MessageBodyWriter` that throws, an SSE method that throws, a sub-resource reached through a
  dynamic locator, a `WebApplicationException` without a response, and `Invoker.renderThrowable`: all red before the
  fix, on the body.
- **Cause**: `DefaultCassiniHttpAdapter.dispatch` answered every exception that reached it with a `text/plain` 500
  whose body was `e.getMessage()`. An `Error` reaches it too: `Invoker.handleResourceThrowable` (and
  `Invocation.fail` for an asynchronous result, `DynamicLocatorDispatch.asException` for a locator) wraps any
  `Throwable` that is not an `Exception` in `new IllegalStateException(cause)`, whose message is `cause.toString()`,
  hence `java.lang.AssertionError: …`. `Invoker.renderThrowable` and `renderWebAppException` wrote the message the
  same way, for a failure without a mapper or a response of its own.
- **Fix**: the three answer a bare `500`: no body, no `Content-Type`, as the Chappe and JDK transports answer theirs
  (CASSINI-005, CASSINI-006) and as an unmapped `WebApplicationException` without an entity is answered. The log line
  keeps the message and the stack trace. A `WebApplicationException`'s own response and a mapper's response are
  unchanged. The wrapping of an `Error` stays: Cassini acts as the container of §3.3.4 and answers the 500 itself.
  Rethrown as it is, the `Error` would reach code that catches exceptions only (`JdkHttpAdapter`, the inline dispatch
  of `ChappeHttpAdapter`, Chappe's `HttpConnection.dispatch`), where nothing turns it into a 500.

## CASSINI-047 — An exception thrown by a sub-resource locator skips the ExceptionMappers
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-exceptions-port-race)
- **Severity**: medium. Spec conformance (Jakarta REST 4.0 §3.3.4, §4.4): the application's mapper never ran, and the
  client got a bare `500` instead of the mapper's response.
- **Symptom**: a sub-resource locator that throws an exception other than a `WebApplicationException` (a
  `RuntimeException` the application maps, for example `EntityNotFoundException` → `404`) answers `500`, and the
  failure is logged as unmapped (`Cassini dispatch error`), on both locator paths: a locator that returns a typed
  sub-resource (static routes) and one that returns `Object` (dynamic dispatch). The same exception thrown by a method
  of the located sub-resource reaches its mapper. A `WebApplicationException` thrown by a locator was answered right.
  The official TCK does not exercise it: no locator of the TCK throws from its body; its locator tests only throw from
  the conversion of a locator parameter, which Cassini turns into a `WebApplicationException` before the locator runs.
- **Minimal repro**: `LocatorExceptionMappingTest.anExceptionTheApplicationMapsIsAnsweredByItsMapper` (cassini-core),
  `/typed/mapped` and `/object/mapped`, and `theResponseFiltersRunOnTheMappedResponseOfAStaticLocatorAsOnAResourceMethods`
  on `/typed/mapped`: red before the fix (`500` instead of the mapper's `409`).
- **Cause**: `Invoker.resolveTarget` (static path) and `DynamicLocatorDispatch.walkThenDispatch` (dynamic path) handed
  only a `WebApplicationException` cause of the locator's `InvocationTargetException` to `renderWebAppException`; any
  other cause was thrown at once (`Invocation.fail`, `asException`), without asking `ExceptionMapperRegistry`, so it
  reached `DefaultCassiniHttpAdapter.dispatch` as an unmapped failure.
- **Fix**: both go through the handler of a resource method's failure: `Invoker.mapResourceThrowable` (extracted from
  `handleResourceThrowable`, and reused by `mapFilterThrowable`) renders a `WebApplicationException` or asks the
  mappers, and runs the response filters on the static path. Only a failure no mapper handles is still thrown, and
  answered with the bare `500` of CASSINI-046.

## CASSINI-048 — Test servers pick a free port, close it, then bind it again: another process can take it
- **Date**: 2026-11-14 — **Status**: FIXED in the tests (fix/locator-exceptions-port-race); see "Not covered"
- **Severity**: low (test only). A flaky build, not a defect of what ships.
- **Symptom**: a full `-Pquality` build failed once in `cassini-examples-jdkhttp`: all 7 tests of `TodoResourceTest`
  errored with `java.net.ProtocolException: Invalid status line: "SSH-2.0-OpenSSH_10.0p2 Debian-7+deb13u4"`. The
  client reached an SSH server on the test server's port.
- **Minimal repro**: the race cannot be forced from a test. The mechanism was checked on macOS with JDK 25 (scratch
  program, not committed): a listener on `127.0.0.1:P` does not stop the JDK `HttpServer` from binding `*:P`, and a
  client of `127.0.0.1:P` then reaches that listener; a listener on `127.0.0.1` can also bind the port of a running
  `*:P` server and take its `127.0.0.1` clients. Only a server bound on `127.0.0.1:0` refuses a second listener on its
  port (`BindException`).
- **Cause**: the test servers took a port with `new ServerSocket(0)`, closed it, and had the server bind it later.
  Another process could take the port in between. In `cassini-examples-jdkhttp` the server then bound the wildcard
  address (`JdkHttpAdapter.serve(int)`), so a listener on `127.0.0.1` shadowed it silently instead of failing the
  bind.
- **Fix**: each server binds port 0 itself and the test reads the port it got. Chappe servers (`cassini-examples-vauban`,
  `cassini-it-vauban`, `cassini-it-weld`) bind `127.0.0.1` on port 0 and read `Server.port()`.
  `cassini-examples-jdkhttp` binds its `HttpServer` on `127.0.0.1:0` with `JdkHttpAdapter.asHandler()`, since
  `serve(int)` binds every address. `cassini-examples-chappe` asks `SeBootstrap` for `FREE_PORT` and reads
  `configuration().port()`.
- **Not covered**: the same pick-then-bind remains in main code. `ChappeRuntimeDelegate.portOf` and
  `JdkHttpRuntimeDelegate` (`SeBootstrap` with `FREE_PORT` or no port) pick a port on `127.0.0.1` and bind it again,
  the JDK one on every address; `CassiniTestHarness.freePort` does it for a harness without a fixed port, with
  retries. `CassiniTestHarnessTest.aFixedPortIsUsedAsGiven` needs a free port number before the start, by design.
  Fixed by CASSINI-049.

## CASSINI-049 — `SeBootstrap` with a free port picks the port, builds the application, then binds the port again
- **Date**: 2026-11-14 — **Status**: FIXED (fix/sebootstrap-port-locator-filters)
- **Severity**: low. A race at start, but a silent one with the JDK transport: the instance could serve none of its
  loopback clients while another process answered them.
- **Symptom**: `SeBootstrap` with `FREE_PORT`, or without a port, on the Chappe transport fails to start with
  `ChappeException$ServerException: Failed to bind to 127.0.0.1:<port>` / `BindException` when another process takes
  the port while the application is built. On the JDK transport the start succeeds, and on macOS a client of
  `127.0.0.1:<port>` reaches the other process.
- **Minimal repro**: `ChappeSeBootstrapTest.a_free_port_is_bound_by_the_server_itself_so_nothing_can_take_it_before`
  and `JdkHttpSeBootstrapTest.a_free_port_is_bound_by_the_server_itself_on_the_loopback_address`: the application's
  `getClasses()` listens on `127.0.0.1:<next ephemeral port>`. macOS hands out its ephemeral ports in sequence, so
  that is the port the instance picked: red before the fix (`BindException`; `SocketTimeoutException` from the
  listener that is not the instance). On a system that picks ephemeral ports at random both tests pass either way.
  `JdkHttpSeBootstrapTest.without_a_port_the_instance_listens_on_a_free_loopback_port` was red too (bound on `::`).
- **Cause**: `ChappeRuntimeDelegate.portOf` and the `JdkHttpRuntimeDelegate` instance took a port with
  `new ServerSocket(0, 50, 127.0.0.1)`, closed it, built the `CassiniStack` (which runs the application's code), and
  only then had the server bind that port. The JDK transport bound it on every address (`JdkHttpAdapter.serve(int)`):
  on macOS that bind succeeds beside a listener on `127.0.0.1`, which keeps the loopback clients (CASSINI-048).
  `CassiniTestHarness.freePort` did the same, with five attempts.
- **Fix**: the server binds port 0 itself and the effective configuration reports the port it got (Jakarta REST
  §5.2, `SeBootstrap.Configuration.FREE_PORT`: the implementation chooses a free port; `Instance.configuration()` is
  the actual one). Chappe binds `127.0.0.1:0` and reads `Server.port()`. The JDK transport binds `127.0.0.1:0`
  through the new `JdkHttpAdapter.serve(InetSocketAddress)`, not every address: on macOS a bind of port 0 on every
  address can land on a port a listener holds on `127.0.0.1` (scratch check: 20 times out of 20 on the next ephemeral
  port), as Chappe notes for its own wildcard binds (CHAPPE-004). An explicit port is unchanged: Chappe binds it on
  `127.0.0.1`, the JDK transport on every address. `CassiniTestHarness` binds port 0 and reads `Server.port()`; it
  retries a fixed port only. No test of the harness fails before the fix: Chappe retries a failed bind for about a
  second, and by the harness's next attempt the other processes of the machine have moved the ephemeral counter on.

## CASSINI-050 — A resource method reached through a locator that returns `Object` runs no container filter
- **Date**: 2026-11-14 — **Status**: FIXED (fix/sebootstrap-port-locator-filters)
- **Severity**: medium. Spec conformance (Jakarta REST 4.0 §6.5.1, §6.5.2, §4.4, §6.7.1), and a security one: an
  authentication or authorization filter, global or `@NameBinding`, never ran on such a method, so the method
  answered as if the filter had let the request through.
- **Symptom**: on a sub-resource method reached through a sub-resource locator that returns `Object` (an instance, or
  a `Class` resolved at run time, §3.4.1), no post-matching `ContainerRequestFilter` and no `ContainerResponseFilter`
  ran, global or bound by name to the method or its class; nor did the response filters on the response mapped from
  an exception of the method or of the locator. The same method reached through a locator that returns its type ran
  them all. Seen while fixing CASSINI-047. The official TCK does not exercise it: its only `Object` locators
  (`spec/resource/requestmatching`) are deployed without any container filter, and its `Class` locator
  (`jaxrs21/spec/classsubresourcelocator`) returns a typed `Class<SubResource>`, which Cassini routes statically
  (checked from the TCK 4.0.1 bytecode).
- **Minimal repro**: `LocatorFilterTest` (cassini-core): `/object/item`, `/object/class`, `/object/item/audited`,
  `/object/audited-item`, `/object/item/mapped` (no request filter in the trail, no response filter header) and
  `/object/failing` (no global response filter on the mapped `409`): the 6 dynamic cases red before the fix, the 5
  `/typed` ones green. `LocatorExceptionMappingTest.theResponseFiltersRunOnTheMappedResponseOfALocatorAsOnAResourceMethods`
  now covers the `/object` paths too.
- **Cause**: `DynamicLocatorDispatch.invokeFinalOnInstance` ran the final method through its own copy of a subset of
  `Invoker.invokeInternal` (negotiation, arguments, the call, the `CompletionStage`, the writer) without its
  post-matching filters and response filters, and the locator chain handed no request context to the error paths,
  so a mapped response skipped the response filters too.
- **Fix**: the copy is gone. `Invoker.invokeLocated` runs the final method through the phases of `invokeInternal`,
  the post-matching filters and the response filters included, on the object the chain returned (`resolveTarget`
  takes it as the target instead of resolving one). The filters bound by name are matched on the final method and
  its class, and a filter's `@Context ResourceInfo` names that method. The locator chain gets a post-matching
  request context when there are response filters (`Invoker.locatorContext`): the response mapped from a locator's
  failure goes through the filters bound to the locator's route, the global ones, since no resource method is matched
  yet (§6.7.1). The dynamic path also gains what the static one had and the copy lacked: a failed `CompletionStage`
  and a writer failure reach the `ExceptionMapper`s, and `@Suspended` / `SseEventSink` parameters are prepared.
- **Follow-ups**: three gaps seen here have their own entries: CASSINI-051 (the static path ran the post-matching
  filters before the locators), CASSINI-052 (a `DynamicFeature` never saw the methods of a class a locator returns at
  run time) and CASSINI-053 (no response filter on a `404`, `405`, `406` or `415`).

## CASSINI-051 — With a typed sub-resource locator, the post-matching filters run before the locators
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §3.7.2, §6.5.1, §6.7.1); the two locator paths disagreed.
- **Symptom**: on a resource method reached through a sub-resource locator that returns a typed sub-resource, the
  post-matching request filters ran before the locators; through a locator that returns `Object` they ran after them.
  When such a typed locator threw, its mapped response went through the response filters bound by name to the method
  the locator would have led to, though no resource method was matched. The official TCK does not exercise it: none of
  its packages that deploy a container filter has a sub-resource locator (checked from the TCK 4.0.1 bytecode).
- **Minimal repro**: `LocatorFilterTest` (cassini-core): `thePostMatchingFiltersRunAfterTheLocators` on `/typed/ordered`
  gave `[global request plain, locator]` (`/object/ordered` gave `[locator, global request plain]`), and
  `theGlobalResponseFiltersRunOnTheMappedResponseOfALocator` on `/typed/failing/audited` carried the `X-Audited` header
  of the bound response filter. Both red before the fix.
- **Spec**: §3.7.2 counts the locators in the matching: step 2 takes the sub-resource locator `L` whose template
  matched, sets `C'` to the class it leads to and goes back to step 2a, and step 3 outputs "`O` = instance of resource
  class matched, `D` = resource method matched from `M`"; in the section's own example, `O` is the `WidgetResource`
  instance that the locator `getWidget` returned. §6.5.1: "a global `ContainerRequestFilter` is executed after resource
  matching unless annotated with `@PreMatching`". §6.7.1: when no resource method has been matched at the time of the
  exception, "only global filters and interceptors will be included". Jersey and RESTEasy agree: Jersey invokes a
  locator in its routing stage (`SubResourceLocatorRouter`), which `ApplicationHandler` chains before the post-matching
  filtering stage; RESTEasy's `ResourceLocatorInvoker` resolves the locator's object, then
  `ResourceMethodInvoker.invokeOnTarget` runs the post-matching request filters.
- **Cause**: `Invoker.resolveTarget`, which walked the static locator chain, ran after `runPostMatchingFilters`, and
  rendered a locator's failure with the post-matching context and the route of the final resource method.
- **Fix**: `Invoker.walkStaticLocators` walks the chain before the post-matching filters, as `DynamicLocatorDispatch`
  does on the dynamic path. A locator's failure is rendered with `Invoker.locatorContext`, now marked unmatched
  (`CassiniRequestContext.markUnmatched`), for which `ResponsePipeline` runs the global response filters only, on
  both paths. Unchanged, for the TCK: on the static path the negotiation (`415`, `406`) still comes before the
  locators, and the root resource of a route without locator is still created after the post-matching filters. (The
  arguments, which came before the locators too, come after the post-matching filters since CASSINI-056.)

## CASSINI-052 — A `DynamicFeature` misses the classes a locator returns at run time, and runs twice for some methods
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: medium. Spec conformance (Jakarta REST 4.0 §6.5.3, §3.4.1), and a security one: a filter that a
  `DynamicFeature` binds (an authorization check such as `RolesAllowedDynamicFeature`) never ran on a method of a
  class that a locator returns as `Object`, so the method answered as if the check had passed.
- **Symptom**: the dynamic features ran once per route at startup. A class that a sub-resource locator returns as
  `Object` has no route then, so no feature ever saw its methods, and the filters a feature would bind to them never
  ran. A method that several typed locators lead to has one route per locator: the features ran once per route and
  bound their filters as many times, and each filter ran that many times per request. The two routes that stand for a
  locator returning `Object` were handed to the features too, as resource methods of the class `Object`. The official
  TCK does not exercise it: its two packages with a dynamic feature (`spec/filter/dynamicfeature`,
  `jaxrs31/spec/extensions`) have no locator.
- **Minimal repro**: `LocatorFilterTest` (cassini-core): `aDynamicFeatureBindsItsFiltersOnceToEachMethodALocatorLeadsTo`
  ran the bound filter 3 times on `/typed/item/dynamic`, `/object/item/dynamic` and `/object/class/dynamic` (`Item` is
  reached by three typed locators) and never on `/object/runtime-only/dynamic`; `aDynamicFeatureSeesEachResourceMethodOnce`
  listed 25 configurations for 11 methods, `Object.item` twice among them. All red before the fix.
- **Spec**: §6.5.3: dynamic features "are used to augment the set of filters and entity interceptors bound to a
  resource method. [...] JAX-RS implementations SHOULD resolve dynamic features for filters and interceptors once for
  each resource method. It is RECOMMENDED to process dynamic features at application deployment time." §3.4.1: the
  methods of the object a locator returns are "treated like a normal resource method", and its class MUST be
  determined from the object at run time, so deployment time cannot know them all. Jersey builds the model of the
  class a locator returns at run time (`RuntimeLocatorModelBuilder`, cached per class), and each
  `ResourceMethodInvoker` it builds runs the dynamic features; RESTEasy's `ResourceLocatorInvoker` keeps a registry
  per class of the returned object, whose `ResourceMethodInvoker`s run the server dynamic features when built. Neither
  runs a feature for a locator.
- **Cause**: `FilterRegistry.applyDynamicFeatures` ran the features for every route `CassiniStackBuilderImpl` passed at
  startup, without telling routes of the same method apart or leaving out the dynamic-locator routes, and
  `DynamicLocatorDispatch` never ran them for the routes of a class it scans at run time.
- **Fix**: `FilterRegistry.applyDynamicFeatures(ResourceMethod)` runs the features once per resource class and method
  and skips the dynamic-locator routes. `DynamicLocatorDispatch.dispatchOnInstance` calls it before running the method
  of a class returned at run time; the first request to reach that method configures it, under a lock, and the method
  counts as configured only once the features ran. The registry's filter and interceptor lists are now copied on
  write, so that a request reading one while a feature registers a filter for another method reads it whole.

## CASSINI-053 — No response filter runs on a `404`, `405`, `415` or `406` of the matching
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §3.7.2, §3.3.4, §4.4, §6.7.1); in practice a CORS or
  security-header response filter left these answers without its headers, so a browser could not read them.
- **Symptom**: a request the matching rejects got its `404` (no resource), `405` (no method), `415` (no consumer) or
  `406` (no producer) without any `ContainerResponseFilter`, global ones included, even when an `ExceptionMapper`
  mapped it: at the root router, in the negotiation of a matched route, and in the router of a class a locator returns
  as `Object`. The official TCK does not exercise it: none of its packages that deploy a response filter expects one
  of these statuses (checked from the TCK 4.0.1 bytecode; `ee/rs/container/responsecontext` names `NOT_ACCEPTABLE`
  only as the status its own filter sets on a failure).
- **Minimal repro**: `UnmatchedResponseFilterTest` (cassini-core): `theGlobalResponseFiltersRunOnARequestTheMatchingRejects`
  (`GET /missing`, `DELETE /plain`, `POST /plain` in JSON, `GET /plain` accepting JSON, `GET /object/sub/missing`,
  `DELETE /object/sub`, `GET /object/sub` accepting JSON) and `theGlobalResponseFiltersRunOnAMapped404`: no `X-Global`
  header on any of the 9 answers before the fix.
- **Spec**: §3.7.2: "All exceptions reported by this algorithm MUST be processed as described in Exceptions", and the
  algorithm "MUST generate" a `NotFoundException` (404), `NotAllowedException` (405), `NotSupportedException` (415) or
  `NotAcceptableException` (406). §3.3.4: the response of a `WebApplicationException`, its own or its mapper's, "is
  then processed according to Return Type", as a resource method's. §4.4: "a mapped `Response` MUST be processed
  using the ContainerResponse filter chain". §6.7.1: the chain depends on "whether a resource method has been matched
  or not at the time the exception is thrown"; when none is, "only global filters and interceptors will be included".
  Jersey pushes its response filter stage, with the global response filters, in the pre-matching phase, so they run
  on the answers of the routing too (`ContainerFilteringStage`); RESTEasy's `ServerResponseWriter.executeFilters`
  takes the global ones (`postMatch(null, null)`) when no resource method is matched.
- **Cause**: `DefaultCassiniHttpAdapter.noRoute` rendered through `Invoker.renderThrowable`, and
  `Invoker.negotiate` and `DynamicLocatorDispatch.dispatchOnInstance` through `renderWebAppException`, all without a
  request context, and the response filters only run with one.
- **Fix**: those answers get a request context marked unmatched (`Invoker.unmatchedContext`, which the locator
  failures of CASSINI-051 use too): `ResponsePipeline` runs the global response filters on them, not the bound ones.
  `Invoker.renderThrowable(Throwable, CassiniHttpExchange)` does it for the router's `404` and `405`. The automatic
  `OPTIONS` answer (§3.3.5) is unchanged: it is no rejection.

## CASSINI-054 — A provider's `@Context` fields keep the previous request when no resource method is matched
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: medium. Spec conformance (Jakarta REST 4.0 §9.2, §6.7.1), and a leak between requests: a response
  filter could read another client's headers (an `Authorization` header, a cookie) and act on them.
- **Symptom**: a singleton response filter, or a reader or writer, with `@Context HttpHeaders`, `UriInfo` or
  `ResourceInfo` fields, run on a response with no matched resource method (a pre-matching abort, the failure of a
  sub-resource locator, and since CASSINI-053 a rejected request), kept the values injected for the last matched request
  it had processed: its headers, its URI and its resource method. Found while fixing CASSINI-053. The official TCK
  does not exercise it: none of its response filters has a `@Context` field and runs on such a response.
- **Minimal repro**: `UnmatchedProviderContextTest` (cassini-core): `GET /echo` with `X-Who: first`, then a `404`, a
  `405`, a `415`, a failing locator or a pre-matching abort with `X-Who: second`. The filter echoed `first`, and
  `get` as the resource method after the locator. All 5 cases red before the fix.
- **Spec**: §9.2: `@Context` values describe the current request. §6.7.1: when no resource method is matched, "only
  global filters and interceptors will be included. Note that a filter or interceptor invoked in case 2 will not have
  access to resource-dependent information, such as that returned by an injectable instance of `ResourceInfo`."
- **Cause**: `Invoker.injectProviderContexts` returned without injecting when the request scope held no matched route,
  and the scope held the route of the locator chain when a locator failed.
- **Fix**: with no matched resource method, `injectProviderContexts` injects for the request alone (an empty match:
  no path parameters, no route), and `FieldInjector`'s `ResourceInfo` gives a `null` method and class for it.
  `ResponsePipeline` injects the response filters of an unmatched response that way, with the exchange of its request
  context.

## CASSINI-055 — A locator returning `Object` routes the returned class under its `@Path` and ignores its media types
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §3.4.1, §3.7.2, §3.5); the two locator paths disagreed.
- **Symptom**: when a sub-resource locator returning `Object` returned an object whose class carries `@Path`, the
  object's routes were prefixed with that `@Path`: `GET /obj/sub` answered `404` and `GET /obj/sub/<class path>`
  answered the class's `@GET`; a typed locator returning the same class answered `/obj/sub`. The class-level
  `@Produces` and `@Consumes` of any class an `Object` locator returns were ignored, so its methods accepted and
  produced any media type. Found while working on CASSINI-050 to CASSINI-053. The official TCK does not exercise it: its only `Object`
  locators (`spec/resource/requestmatching`, `l2locator`) return classes with no class-level `@Path`, `@Produces` or
  `@Consumes` (checked from the TCK 4.0.1 bytecode).
- **Minimal repro**: `SubResourceLocatorTest` (cassini-core):
  `aLocatorIgnoresThePathOfTheClassItReturnsAndKeepsItsMediaTypes` on `/loc/dyn-annotated` answered an empty `404`
  where `/loc/typed-annotated`, the same class behind a typed locator, answered `annotated`. Red before the fix.
- **Spec**: §3.4.1: the object a locator returns "is used to handle the request", and its class MUST be determined
  from the object at run time. §3.7.2, in the section's example: "the `@Path` annotation on `WidgetResource` is
  ignored for the request `GET widgets/1`", where `WidgetResource` is the class a locator returns. §3.5: "Use of these
  annotations on a resource method overrides any on the resource class". Jersey models the returned class from its
  annotations (`Resource.builder(locatorClass)`) and builds its router in sub-resource mode
  (`RuntimeLocatorModelBuilder.createRouting`: `buildModel(..., true)`).
- **Cause**: `DynamicLocatorDispatch.scanInstanceClass` scanned a class carrying `@Path` as a root resource
  (`ResourceScanner.discover`), and `addRoutes` read the media types of each method only.
- **Fix**: `scanInstanceClass` scans every returned class as a sub-resource class, and a method that declares no
  `@Produces` or `@Consumes` takes the class's. The routes of a class are still built once per class.

## CASSINI-056 — What a request filter changes in the request never reaches the resource method
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: medium. Spec conformance (Jakarta REST 4.0 §6.2, §6.5.1, `ContainerRequestContext`); in practice a
  filter that decompresses or decrypts the entity, rewrites a header, authenticates in a post-matching filter, or
  reroutes a request with a query had no effect on the resource method, or failed the request.
- **Symptom**: the resource method got the request the client sent, whatever the request filters changed: a header
  set through `getHeaders()` was not seen by `@HeaderParam`, `HttpHeaders` or the entity's `Content-Type`; a stream set
  with `setEntityStream` by a pre-matching filter was ignored; after `setRequestUri` or `setMethod` in a pre-matching
  filter, the routing used the new values, but `@QueryParam`, `UriInfo` and `Request.getMethod()` gave the old ones,
  and the router of a class a locator returns as `Object` routed on the old method (`405`). A post-matching filter
  that called `setEntityStream` or `setSecurityContext` failed with an `IllegalStateException` (`500`), and its header
  changes came after the arguments were resolved. Found while working on CASSINI-050 to CASSINI-053. The official TCK
  does not exercise it: each of its request filters that changes the request aborts it, in a pre-matching filter,
  before any resource method runs (`ee/rs/container/requestcontext`, checked from the TCK 4.0.1 bytecode), and its
  post-matching ones only read the request or abort it.
- **Minimal repro**: `RequestFilterChangesTest` (cassini-core): 14 of its 16 cases red before the fix (the two without
  any change pass): `who=client` where a filter set `X-Who`, `body=from client` where a pre-matching filter
  set the entity, `500` where a post-matching filter set the entity or the security context, `q=sent` and
  `method=POST` after `setRequestUri` and `setMethod`, `405` on the locator path after `setMethod`.
- **Spec**: §6.2: request filters may modify "the request before it is processed by the resource method".
  `ContainerRequestContext#setEntityStream` and `#setSecurityContext` throw `IllegalStateException` "in case the method
  is invoked from a response filter", and only `#setMethod` and `#setRequestUri` throw when "not invoked from a
  pre-matching request filter". §6.5.1: post-matching filters run "after resource matching", before the method.
  Jersey resolves the arguments in `ResourceMethodInvoker`, after its request filtering stage, from the
  `ContainerRequest` the filters changed; RESTEasy's `ResourceMethodInvoker.invokeOnTarget` runs the post-matching
  filters, then injects the arguments from the same `HttpRequest`.
- **Cause**: `CassiniRequestContext` kept the filters' changes to itself: the header copy, the entity stream, the method
  and the URI never reached the exchange the rest of the request reads (only the security context did, through an
  exchange attribute). It also refused `setEntityStream` and `setSecurityContext` in a post-matching filter. And
  `Invoker` resolved the arguments, entity included, before running the post-matching filters.
- **Fix**: `CassiniRequestContext.filteredExchange()` gives the exchange as the filters left it: a `FilteredExchange`
  that answers the headers, the entity stream, the method and the request URI from the context, wherever a filter read
  or changed them, and delegates everything else, the response included, to the transport's exchange; the exchange
  itself when no filter touched them. `DefaultCassiniHttpAdapter` routes and dispatches that exchange after the
  pre-matching filters, and `Invoker` swaps it in after the pre-matching filters it runs itself and after the
  post-matching ones; when a filter set the entity stream, the entity a locator's `@FormParam` had read is forgotten.
  The arguments are resolved after the post-matching filters (order: negotiation, locators, post-matching filters,
  arguments, target). `setEntityStream` and `setSecurityContext` throw in a response filter or
  on a context injected into a resource only. The base URI stays the transport's (`requestUriRaw`). TCK risk: the
  order of the arguments changes for every request that has post-matching or response filters; the TCK packages with
  post-matching filters abort or throw in them (`requestcontext`, `illegalstate`, `security`, `spec/filter/exception`).

## CASSINI-057 — No response filter runs when the arguments of a matched resource method fail
- **Date**: 2026-11-14 — **Status**: FIXED (fix/locator-filter-order)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §6.7.1); in practice a CORS or security-header response filter
  left these `404` and `400` answers without its headers.
- **Symptom**: when a parameter of a matched resource method did not convert (`404` for a query parameter, `400` for a
  header) or its entity did not read (`400`), the answer, mapped or not, went through no response filter, global or
  bound. An entity that did not read went through them only when the application had a pre-matching filter, whose
  context the error path reused. Found while fixing CASSINI-056, which moved the arguments after the post-matching
  filters. The official TCK does not exercise it: the resource methods of its packages with a response filter take
  no parameter or a `String` entity (checked from the TCK 4.0.1 bytecode).
- **Minimal repro**: `ArgumentFailureFilterTest` (cassini-core): `GET /args/query?n=abc` (`int` query parameter),
  `GET /args/header` with `X-N: abc` (`int` header parameter) and `POST /args/entity` (a reader that throws) answered
  `404`, `400` and `400` without the `X-Global` and `X-Bound` headers of the response filters. All 3 red before the fix.
- **Spec**: §6.7.1: "If a web resource had been matched before the exception was thrown, then all the filters in the
  ContainerResponse chain for that resource MUST be invoked". The arguments are resolved for the matched method.
  Jersey resolves them in `ResourceMethodInvoker`, inside the request scope whose response filtering stage was pushed
  at pre-matching, and that stage runs the bound filters once the method is matched.
- **Cause**: `Invoker.resolveArguments` rendered a `WebApplicationException` without a request context, which the
  response filters need, and its other failures with the pre-matching context only (`errorContext`). The arguments
  were resolved before any post-matching context existed.
- **Fix**: since CASSINI-056 the arguments come after the post-matching filters, so their failures are rendered with
  the post-matching context (`Invoker.argumentsContext`), which exists whenever there are response filters: the global
  ones and those bound to the method run.

## CASSINI-058 — No response filter runs on the automatic answer to an OPTIONS request
- **Date**: 2026-11-14 — **Status**: FIXED (fix/options-and-base-uri)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §3.3.5, §6.5.1); in practice a CORS response filter left the
  answer to a preflight request without its headers.
- **Symptom**: an `OPTIONS` request to a resource with no `@OPTIONS` method got the automatic `200` with its `Allow`
  header, but no response filter, global or bound, processed it. The `404` and `405` that the same router builds from
  the same metadata go through the global response filters since CASSINI-053. Listed as uncertain while fixing
  CASSINI-050 to CASSINI-057. The official TCK does not exercise it: none of its packages that send `OPTIONS`
  (`ee/rs/options`, `ee/rs/get`, `spec/resource/requestmatching`, ...) registers a response filter (checked from the
  TCK 4.0.1 bytecode).
- **Minimal repro**: `UnmatchedResponseFilterTest.theGlobalResponseFiltersRunOnTheAutomaticOptionsAnswer`
  (cassini-core): `OPTIONS /plain` (a `@GET` and a `@POST` method) answered `200` with its `Allow` header and without
  the `X-Global` header of the global response filter. Red before the fix.
- **Spec**: §3.3.5: "On receipt of an OPTIONS request an implementation MUST either: Call a method annotated with a
  request method designator for OPTIONS or, if none present, Generate an automatic response using the metadata
  provided by the JAX-RS annotations on the matching class and its methods." §6.5.1: "A filter or interceptor that
  has no annotations is assumed to be bound globally, i.e. it applies to all the resource methods in an
  application." §6.7.1: "If a web resource has been matched [...] everything bound to the method as well as
  globally; Otherwise, only global filters and interceptors will be included." The spec does not say whether the
  automatic answer is filtered. Jersey generates it as a resource method (`OptionsMethodProcessor`), so its global
  request and response filters run; RESTEasy throws `DefaultOptionsMethodException` during the matching and writes
  its response through the global response filters only. Both run the global response filters.
- **Cause**: `DefaultCassiniHttpAdapter.noRoute` built the `OPTIONS` answer as a transport response, bypassing the
  response pipeline that its `404` and `405` go through.
- **Fix**: the answer is a `Response` rendered by `Invoker.renderUnmatched`, through the global response filters with
  the request context of a request no resource method matched (`Invoker.unmatchedContext`), as the `404` and `405`.

## CASSINI-059 — The base URI a pre-matching filter sets is ignored after the filter
- **Date**: 2026-11-14 — **Status**: FIXED (fix/options-and-base-uri)
- **Severity**: medium. API contract (`ContainerRequestContext.setRequestUri(URI, URI)`, Jakarta REST 4.0 §6.2); in
  practice a filter behind a reverse proxy that moves the application under a public prefix got `404`, or wrong
  `UriInfo` and `Location` values.
- **Symptom**: after a pre-matching filter called `setRequestUri(base, uri)`, the request was matched on the path of
  `uri` relative to the context path of the transport, not to `base`: `/api/where/sub` with the base
  `http://public.example/api/` answered `404`. When it matched, `UriInfo.getBaseUri()` and `resolve()` in the resource
  method and in the later filters, and the `Location` of `Response.created` with a relative URI, kept the transport's
  base URI. Only the pre-matching filter's own `getUriInfo()` gave the new base. Listed as uncertain while fixing
  CASSINI-056. The official TCK does not route after it: its `requestcontext` `setRequestUri2` filter sets the base
  `http://localhost:888/otherbase`, then aborts with `UriInfo.getAbsolutePath()` (checked from the TCK 4.0.1
  bytecode), which stays as it was.
- **Minimal repro**: `RequestFilterBaseUriTest` (cassini-core): a pre-matching filter sets the base and request URIs
  its headers give. `GET /api/where/sub`, `GET /api/object/where/sub` (an `Object` locator), a base without its
  trailing `/` on another authority than the request URI, and a `POST` for a relative `Location` answered `404`; with a transport
  context path `/ctx` and the base `http://public.example/`, `UriInfo.getBaseUri()` gave
  `http://public.example/ctx/`. 5 of 6 red before the fix; the sixth, `setRequestUri(URI)` alone, keeps the base.
- **Spec**: `ContainerRequestContext.setRequestUri(URI, URI)`: "Set a new request URI using a new base URI to resolve
  the application-specific request URI part", `baseUri`: "base URI that will be used to resolve the
  application-specific part of the request URI"; `setRequestUri(URI)`: "using the current base URI of the
  application". §6.2: a `@PreMatching` filter "has the ability to modify the input to the matching algorithm".
  `UriInfo.getBaseUri()`: "Get the base URI of the application. URIs of root resource classes are all relative to
  this base URI." Jersey's `ContainerRequest.setRequestUri(URI, URI)` replaces both URIs, and the routing and its
  `UriInfo` take the path relative to the new base; RESTEasy's `PreMatchContainerRequestContext` passes both to
  `HttpRequest.setRequestUri(URI, URI)`, which rebuilds its `ResteasyUriInfo` on them, so the matching path is
  relative to the new base too.
- **Cause**: `CassiniRequestContext` kept the base for its own `getUriInfo()` view only. The routing path stripped the
  transport's context path (`FilteredExchange.routingPath`), `FilteredExchange` gave the transport's context path, and
  `CassiniUriInfo.getBaseUri()` and `Invoker.publishBaseUri` built the base from the request URI and that context
  path.
- **Fix**: `CassiniRequestContext.filteredExchange()` hands the base to `FilteredExchange`, normalised to end with
  `/`. Its `contextPath()` is then the path of that base, which the routing, `UriInfo.getPath()` and the request
  contexts read, and `FilteredExchange.baseUriOf` gives the absolute base to `CassiniUriInfo.getBaseUri()` and to the
  response builder (`Invoker.publishBaseUri`). A relative base is completed with the request's scheme and authority.

## CASSINI-060 — No automatic OPTIONS answer in the class a locator returns as Object
- **Date**: 2026-11-14 — **Status**: FIXED (fix/options-and-base-uri)
- **Severity**: low. Spec conformance (Jakarta REST 4.0 §3.3.5); in practice a CORS preflight request to such a
  sub-resource failed.
- **Symptom**: an `OPTIONS` request to a sub-resource with no `@OPTIONS` method answered `405`, with an `Allow` header,
  when a locator returned the sub-resource as `Object`; through a typed locator or at the root it got the automatic
  `200`. Found while writing the test of CASSINI-058. The official TCK does not exercise it: its packages that send
  `OPTIONS` have no locator that returns `Object` (checked from the TCK 4.0.1 bytecode).
- **Minimal repro**: `UnmatchedResponseFilterTest.theGlobalResponseFiltersRunOnTheAutomaticOptionsAnswer`
  (cassini-core), row `/object/sub`: `OPTIONS /object/sub`, where `@Path("sub") Object sub()` returns a class with a
  `@GET` method, answered `405`. Red before the fix.
- **Spec**: §3.3.5: "On receipt of an OPTIONS request an implementation MUST either: Call a method annotated with a
  request method designator for OPTIONS or, if none present, Generate an automatic response using the metadata
  provided by the JAX-RS annotations on the matching class and its methods." The matching class is the one the
  locator returned.
- **Cause**: `DynamicLocatorDispatch.dispatchOnInstance` answered `405` whenever the router of the returned class had
  no route for the request method but one for another method; only the root router (`DefaultCassiniHttpAdapter.noRoute`)
  built the automatic `OPTIONS` answer.
- **Fix**: both build it with `Invoker.automaticOptionsAnswer` and write it through the global response filters
  (`Invoker.writeUnmatched`), as CASSINI-058 does at the root.

## CASSINI-061 — A resource or provider of a bounded generic class is not served as its bean under CDI 4.1 §5.2.4
- **Date**: 2026-11-17 — **Status**: FIXED (fix/raw-type-assignability)
- **Severity**: medium. A valid application loses the CDI injection and lifecycle of a `@Dependent` resource or
  provider of a bounded generic class on vauban#335 (BUG-20261117-16), and already on Weld: Cassini builds the class
  itself.
- **Symptom**: with vauban#335, which applies CDI 4.1 §5.2.4 as Weld does, `VaubanBeanProvider.getBean` of `@Provider
  class NumberWriter<T extends Number> implements MessageBodyWriter<T>` threw `IllegalArgumentException: Not managed
  by Vauban: class …NumberWriter` (cause: `UnsatisfiedResolutionException: No bean found for type`). Cassini caught it
  and built the class with its no-arg constructor: no injection, no `@PostConstruct`, and a `500` once the provider or
  resource used an injected bean. `CdiBeanProvider` failed the same way on Weld 6.0.4. On Vauban main the case worked:
  `VaubanContainer.select` took the raw class, though `BeanManager.getBeans` already returned no bean for it.
- **Minimal repro**: `BoundedGenericBeansTest` (cassini-it-vauban): `GET /numbers` on `@Path @Dependent class
  NumberResource<T extends Number>`, whose `Integer` goes through the scope-less `@Provider NumberWriter<T extends
  Number>`, answered `500`; `BoundedGenericBeanTest` (cassini-cdi-vauban): `getBean` threw `Not managed by Vauban`;
  `WeldBoundedGenericBeansTest` (cassini-it-weld): `500` on Weld. Red on vauban#335 and on Weld, green on Vauban main,
  before the fix.
- **Spec**: CDI 4.1 §5.2.4: "A parameterized bean type is considered assignable to a raw required type if the raw
  types are identical and all type parameters of the bean type are either unbounded type variables or
  java.lang.Object." §3.1: a managed bean whose class is generic must be `@Dependent`.
- **Cause**: both providers looked a class up by typesafe resolution of its raw type (`VaubanContainer.select`,
  `BeanManager.getBeans`, `CDI.select`). The bean type of `NumberWriter<T extends Number>` is
  `NumberWriter<T extends Number>`, which the raw type does not resolve.
- **Fix**: typesafe resolution of the raw type stays the first path, so an alternative, a specialization or a producer
  of the class resolves as before, and a class that is no bean still fails. Only a class it resolves no bean for is
  looked up by its bean class: `BeansByClass` (cassini-cdi, exported to cassini-cdi-vauban alone) indexes the beans by
  bean class once, when `getResourceClasses()` runs at stack build. Among the beans of that class it takes those a
  lookup by class takes, the ones with `@Default`, that have the class itself among their bean types, raw or
  parameterized (not a producer the class declares), and resolves them with `BeanManager.resolve`. Only the type match
  changes: a class whose bean has only other qualifiers is still built by Cassini, as before (CASSINI-064, pinned by
  `BoundedGenericBeanTest` on Vauban and `WeldBoundedGenericBeansTest` on Weld). The bean found is then served as one
  the raw class resolves: a reference from `BeanManager.getReference` with the bean type that names the class,
  `NumberWriter<T>`, which is the instance itself for a `@Dependent` bean. The resolution is cached per class, as
  before. Instances are destroyed as before: Vauban destroys no `@Dependent` instance `select` hands out (no
  `@PreDestroy` after the requests nor after the container closes), so `VaubanBeanProvider` keeps no creational
  context; Weld destroys those of `CDI.current().select(type).get()` at shutdown (CASSINI-062), so `CdiBeanProvider`
  makes its instances in the creational context of a contextual it keeps in the application context, released at
  shutdown.
- **Transitional path, a normal-scoped generic bean**: a scope-less generic `@Path` class gets `@RequestScoped` from
  `CassiniScopeExtension`, a definition error under §3.1 that Vauban accepts (Vauban BUG-20261117-35; removed by
  CASSINI-065, the extension gives such a class `@Dependent`); Weld rejects an
  explicit one (WELD-000071). Its bean, found by its bean class, goes the way of a normal-scoped bean its raw class
  resolves: `VaubanBeanProvider` keeps its client proxy (from `getReference`, `getBeans` resolving nothing) and
  `contextualInstance` looks behind it, in both providers. So `@Inject`, the `@Context` fields and the `@PreDestroy`
  at the end of the request work on vauban#335 and on Vauban main (`ScopelessBoundedGenericResourceTest`,
  `RequestScopedBoundedGenericBeanTest`, tagged `vauban-BUG-20261117-35`). This path exists because Vauban accepts the
  scope; the Cassini companion of BUG-35, which gives a generic class `@Dependent`, removes it. Before the fix,
  `getBeans` resolving no bean for the raw class on either Vauban, such a class failed in two ways. On vauban#335
  Cassini built it itself: a class that used `@Inject` answered `500`, while one that used only `@Context` answered
  `200`. On Vauban main `VaubanContainer.select` handed out its client proxy, which `contextualInstance` did not look
  behind: a class that read a `@Context` field answered `500`.
- **Verification**: (1) vauban#335 without the fix: `BoundedGenericBeanTest` 2 errors (`Not managed by Vauban`),
  `BoundedGenericBeansTest` 3 failures and `WeldBoundedGenericBeansTest` 3 failures (`500`); (2) Vauban main without
  the fix: green, 4 and 3 tests; (3) with the fix, green on vauban#335 and on Vauban main, with the existing tests of
  cassini-cdi, cassini-cdi-vauban, cassini-it-vauban and cassini-it-weld. A `CdiBeanProvider` that makes the instance
  in a new creational context turns `theyAreDestroyedWhenAPlainDependentResourceAndProviderAre` red on Weld; a
  `BeansByClass` that also takes the producer `NumberResource` declares turns `BoundedGenericBeanTest` red, and one
  that drops the `@Default` filter turns the qualified-only pins of `BoundedGenericBeanTest` and
  `WeldBoundedGenericBeansTest` red. The committed tests, with the main code of the fix set aside, are red again on
  vauban#335 and on Weld (fix round 1). The request-scoped generic class: `500` and the client proxy handed back as
  the instance on vauban#335 before the transitional path; without the fix, `500` and `Not managed by Vauban` on
  vauban#335, `500` and the client proxy not looked behind on Vauban main; green with it on both (fix round 2). Cost:
  BENCH.md, 2026-11-17.

## CASSINI-062 — On Weld, a `@Dependent` resource stays in memory until shutdown, one per request
- **Date**: 2026-11-17 — **Status**: FIXED 2026-11-18 on `fix/vauban-bug-stack`
- **Severity**: medium. Memory grows with the requests, and a `@PreDestroy` that frees a resource runs only at
  shutdown.
- **Symptom**: `CdiBeanProvider.getBean` makes a `@Dependent` resource with `CDI.current().select(type).get()`. Weld
  keeps the instances of a bean that has a `@PreDestroy` in that `Instance` until the container shuts down: after two
  `GET /plain`, `PlainResource` was created twice and destroyed 0 times; after the server stopped, still 0; after the
  container closed, 2. `PlainFilter`, a `@Dependent` provider, was created once and destroyed at close only.
- **Minimal repro**: Weld 6.0.4, the fixtures of cassini-it-weld (`PlainResource`, `PlainFilter`, counters in
  `Lifecycles`), two requests, then read `Lifecycles.destroyedCount(PlainResource.class)` before and after
  `WeldContainer.close()` (scratch probe C of the CASSINI-061 session; `WeldBoundedGenericBeansTest` pins only that
  the generic fixtures follow the plain ones).
- **Cause** (proved by the fix): Cassini never calls `Instance.destroy` on what it obtained, and per CDI an `Instance`
  keeps
  the `@Dependent` instances it made until it is destroyed itself. Since CASSINI-061, `CdiBeanProvider` makes the
  instances of a bounded generic class in a creational context that lives until shutdown, so they behave the same.
- **Observed on Vauban**: `VaubanBeanProvider`'s `select` never runs the `@PreDestroy` of a `@Dependent` resource, not
  even when the container closes (probe A of the same session: destroyed 0 after close).
- **Fix**: `BeanProvider.getRequestBean` (new, `cassini-api`) returns a resource with what ends it
  (`RequestInstance`); its default serves `getBean` and releases nothing. Cassini's resolver keeps the release with the
  exchange (`RequestCompletion.release`), and `RequestCompletion.run` runs the releases first, then the end-of-request
  action that ends the request scope, the same guard on each: a failure is logged, an `Error` reaches the caller.
  `VaubanBeanProvider` makes a `@Dependent` resource in a creational context of its own and destroys it through its
  bean; `CdiBeanProvider` destroys it through its `Instance.Handle`, a normal-scoped one left to its scope (destroying
  its client proxy would end an `@ApplicationScoped` instance), or through its bean when found by its bean class.
  Providers keep `getBean`: they live as long as the stack.
- **Review round 2** (2026-11-18): `VaubanBeanProvider` released every resource without a client proxy, so a
  `@Singleton` resource was destroyed at the end of each request and handed out again after its `@PreDestroy` (the
  review's probe: created 1, destroyed 3). It now releases a `@Dependent` resource only, as `CdiBeanProvider` does.
  Red: `stack-l3-cassini-red.log`, "CASSINI-062 review round 2 red"
  (`VaubanBeanProviderResolutionTest#aSingletonResourceForARequestIsNeverReleased`) and "CASSINI-062 review round 2
  red, IT" (`SingletonResource` destroyed by the requests); green: `stack-l3-cassini-green.log`, "CASSINI-062 review
  round 2 fix" (cdi-vauban 19 tests, it-weld 14, it-vauban 15).
- **Verification**: red on CASSINI-065's commit, "a generic class without a scope gets @Dependent"
  (`stack-l3-cassini-red.log`, "CASSINI-062 red": on Vauban, `ScopelessBoundedGenericResourceTest` destroyed 0 of 2
  plain and generic resources, with the extension run at start and frozen at build; on Weld,
  `WeldBoundedGenericBeansTest#theyAreDestroyedWhenAPlainDependentResourceAndProviderAre` 0 of 1 each). Green:
  `stack-l3-cassini-green.log`, "CASSINI-062 fix, run 2" (core 701 tests, cdi-vauban 18, it-weld 14, it-vauban 15),
  then the whole reactor, `stack-l3-cassini-full.log`. The frozen run also covers the `@Dependent` default of
  CASSINI-065, which a Vauban freeze records.

## CASSINI-063 — On Weld, `CassiniScopeExtension` adds no scope: a scope-less `@Path` class stays `@Dependent`
- **Date**: 2026-11-17 — **Status**: FIXED (fix/cassini-063-064, 2026-11-29)
- **Severity**: low to medium. On Weld a scope-less resource is `@Dependent`, not `@RequestScoped` as on Vauban and as
  the extension's Javadoc says: no client proxy, a new instance on each lookup, and its `@PreDestroy` at shutdown
  (CASSINI-062).
- **Symptom**: `new Weld().disableDiscovery().addBeanClasses(ScopelessPlain.class)
  .addBuildCompatibleExtensions(CassiniScopeExtension.class).initialize()`, with `@Path("/scopeless-plain") class
  ScopelessPlain` and no scope: the bean's scope is `jakarta.enterprise.context.Dependent`. The same for a scope-less
  bounded generic `@Path` class. On vauban#335 the same extension gives the generic class `@RequestScoped`.
- **Minimal repro**: the probe above, in cassini-it-weld, reading `getBeans(Object.class, Any.Literal.INSTANCE)` for
  the class and printing `getScope()` (scratch probe C of the CASSINI-061 session).
- **Cause (hypothesis)**: `addPathDefaultScope` and `addProviderDefaultScope` declare
  `@Enhancement(types = Object.class, withAnnotations = …)` without `withSubtypes = true`. The CDI 4.1 language model
  then matches `java.lang.Object` alone, which Weld follows; Vauban applies the method to every class. For a provider
  the outcome is the same, `@Dependent` being Weld's default.
- **Cause**: the hypothesis, confirmed: with `withSubtypes = true` Weld calls both methods.
- **Fix**: `withSubtypes = true` on `addPathDefaultScope` and `addProviderDefaultScope`. A generic class gets
  `@Dependent` since CASSINI-065, so a scope-less generic `@Path` class still deploys on Weld (WELD-000071 otherwise).
  Vauban reads `types = Object.class` as every class with or without `withSubtypes` (`BceTypeMatcher`): nothing
  changes there. On Weld, and on any container that follows the language model, a scope-less `@Path` class of an
  archive in discovery mode `all` is now `@RequestScoped`, as the Javadoc and the documentation said: one instance per
  request behind a client proxy, destroyed with the request context.
- **Verification**: `WeldDefaultScopeTest` (cassini-it-weld; red before: `@Path class` was `Dependent`), scopes of a
  plain and a generic scope-less `@Path` class and of a scope-less `@Provider`, and a scope-less resource served over
  HTTP; `CassiniScopeExtensionTest.thePathAndProviderEnhancementsMatchEverySubtypeOfObject`. Logs `red.log` and
  `green2.log` of the session scratchpad (`cassini-063-064/`).

## CASSINI-064 — A resource or provider whose bean has only non-default qualifiers is built by Cassini
- **Date**: 2026-11-17 — **Status**: FIXED (fix/cassini-063-064, 2026-11-29)
- **Severity**: medium. The class is a bean, but Cassini builds it with its no-arg constructor: no injection, no
  interceptors, no `@PostConstruct`, and not the contextual instance of its scope.
- **Symptom**: `@Path("/tagged") @Dependent @Tagged class TaggedResource`, where `@Tagged` is a qualifier: its bean
  has `@Tagged` and `@Any`, not `@Default`. `getResourceClasses()` lists it, but `VaubanBeanProvider.getBean` throws
  `Not managed by Vauban`: `select(type)` and the lookup by bean class require `@Default`. Cassini catches it and
  builds the class itself (`CassiniStackBuilderImpl.resolver` and `instantiateProvider`). `CdiBeanProvider` throws
  `Not a resolvable CDI bean` for it on Weld 6.0.4, for the same reason.
- **Minimal repro**: `BoundedGenericBeanTest.aClassWhoseBeanHasOnlyAnotherQualifierIsStillNotManaged`
  (cassini-cdi-vauban), which pinned the behaviour, the same on Vauban main and on vauban#335, and
  `WeldBoundedGenericBeansTest.aClassWhoseBeanHasOnlyAnotherQualifierIsStillNotResolvable` (cassini-it-weld). Both
  are replaced by the tests of the fix.
- **Cause**: a lookup by class asks for `@Default`, and Cassini has no other qualifier to ask for.
- **Fix**: `BeansByClass.beanOf`, which both providers ask only for a class whose raw type resolves no bean, takes
  the beans of that bean class that name the class among their bean types: those with `@Default` first, as before
  (CASSINI-061), and, when none has it, those of any qualifier, resolved with `BeanManager.resolve`. The bean is
  served by its scope. `@Dependent`: as CASSINI-061 serves one, a new instance on each lookup, a resource destroyed at
  the end of its request. A normal scope: the client proxy, from `BeanManager.getReference` with the bean
  (`BeanOfClass.scopedReference`, typed as `Object` for a class no client proxy stands for, CASSINI-066), which
  `VaubanBeanProvider` keeps in its `Resolution`; `contextualInstance` looks behind it in both providers, so the
  `@Context` fields are set on the instance of the scope. `@Singleton`: its one instance, never released by a request.
- **Verification**: red then green, logs `red.log` and `green2.log` of the session scratchpad (`cassini-063-064/`):
  `QualifiedBeanTest` (cassini-cdi-vauban, `VaubanBeanProvider` and `CdiBeanProvider` on Vauban: `@Dependent`,
  `@RequestScoped`, `@Singleton` resources and a scope-less provider), `QualifiedBeansTest` (cassini-it-vauban) and
  `WeldQualifiedBeansTest` (cassini-it-weld) over HTTP: injection, `@PostConstruct`, `@Context` on a `@RequestScoped`
  resource, one instance per request, destroyed with it, and an injected `@Provider` filter.

## CASSINI-065 — `CassiniScopeExtension` gives a generic `@Path` class `@RequestScoped`, which CDI 4.1 §3.1 forbids
- **Date**: 2026-11-18 — **Status**: FIXED (fix/vauban-bug-stack)
- **Severity**: high once Vauban checks the rule: an application with a scope-less generic `@Path` class no longer
  starts. Before, Vauban accepted the definition error, and Cassini served the class through a transitional path.
- **Symptom**: with Vauban BUG-20261117-35 fixed (a scope an extension adds counts in the CDI 4.1 §3.1 check, as in
  Weld's WELD-000071), `VaubanContainer.builder().addBeanClass(CassiniScopeExtension.class)
  .addBeanClass(ScopelessResource.class).build()`, `@Path class ScopelessResource<T extends Number>` without a scope,
  throws `DefinitionException: ... Managed bean ...ScopelessResource has type parameters and is not @Dependent:
  @jakarta.enterprise.context.RequestScoped`.
- **Minimal repro**: `ScopelessBoundedGenericBeanTest` (cassini-cdi-vauban, formerly
  `RequestScopedBoundedGenericBeanTest`), `ScopelessBoundedGenericResourceTest` (cassini-it-vauban), both tagged
  `vauban-BUG-20261117-35` before; `CassiniScopeExtensionTest.aGenericPathClassOrApplicationWithoutScopeIsDependent`.
- **Spec**: CDI 4.1 §3.1: "If the managed bean class is a generic type, it must have scope `@Dependent`."
- **Cause**: `addPathDefaultScope` and `addApplicationDefaultScope` gave their default scope to any class without one,
  generic or not.
- **Fix**: `CassiniScopeExtension.addDefaultScope` gives a generic class without a scope `@Dependent`, a plain one the
  default of its kind (`@RequestScoped` for `@Path`, `@ApplicationScoped` for an `Application` subclass, `@Dependent`
  for `@Provider`). Cassini looks a resource up on each request, so a generic resource is still one instance per
  request; it is not destroyed at the end of the request, as for any `@Dependent` resource. The transitional
  normal-scoped path of CASSINI-061 is removed: a bean found by its bean class is generic, so `@Dependent`;
  `VaubanBeanProvider` keeps no client proxy for it, and `CdiBeanProvider.contextualInstance` returns the instance
  for a class whose raw type resolves no bean.
- **Verification**: log `session-swap/stack-l3-cassini.log` of the lane L3 scratchpad, Vauban `stack/l3-container`
  with BUG-35 installed in its private repository: "CASSINI-065 red: tests only, Cassini main code of d851fe1" (3
  errors in `ScopelessBoundedGenericBeanTest`, the container refused), "CASSINI-065 red, round 3" (with the test
  failures ignored: `CassiniScopeExtensionTest` 1 failure, `@RequestScoped` given; `ScopelessBoundedGenericBeanTest` 3
  errors; `ScopelessBoundedGenericResourceTest` 1 error, all the `DefinitionException`), and the green runs of
  cassini-cdi, cassini-cdi-vauban, cassini-it-vauban and cassini-it-weld ("CASSINI-065 dev"), then the full reactor
  (`stack-l3-cassini-full.log`, "CASSINI-065 fix: full Cassini reactor clean install with tests": 1176 tests, 0
  failures, 0 errors, 1 skipped).

## CASSINI-066 — A provider or resource whose class has a final method is made with `new` on Vauban, outside CDI
- **Date**: 2026-11-18 — **Status**: FIXED (fix/vauban-bug-stack)
- **Severity**: high on Vauban with BUG-20261118-19/20: a normal-scoped `@Provider` or `@Path` class with a `final`
  method, of its own or of a superclass, runs with nothing injected.
- **Symptom**: `@Provider @ApplicationScoped class FinalFilter implements ContainerRequestFilter` with an `@Inject`
  field and a `public final String name()`. `VaubanBeanProvider.getBean(FinalFilter.class)` throws
  `IllegalArgumentException: Not managed by Vauban`, caused by `UnproxyableResolutionException`, and
  `CassiniStackBuilderImpl.instantiateProvider` falls back to the no-arg constructor: the filter is no bean, its field
  is `null`. A `@RequestScoped` resource of that kind is made the same way on each request. Behind a client proxy that
  does not extend the provider class, the annotations, read on the instance's class and its superclasses, were lost:
  a `@PreMatching` filter ran after matching, a name-bound filter on every method, an `ExceptionMapper<E>` or a
  `MessageBodyWriter<T>` of a raw proxy interface was dropped or applied to every type, a `ParamConverterProvider`
  lost its `@Priority`. On Weld, the lookup threw `UnproxyableResolutionException` out of the stack build.
- **Minimal repro**: `ProviderBehindAClientProxyTest` (cassini-core: a bean provider that hands out proxies
  implementing the provider interfaces only; pre-matching, name binding, exception mapper, writer);
  `FinalMethodProviderTest` (cassini-cdi-vauban: a filter and a resource with a final method);
  `WeldFinalMethodBeansTest` (cassini-it-weld: a name-bound filter and a resource with a final method, on Weld, where
  the lookup of the filter's class threw `WELD-001480` out of the stack build).
- **Spec**: CDI 4.1 §3.10: a class with a non-static, non-private final method is unproxyable as a bean type; a
  lookup of that type throws `UnproxyableResolutionException`. Vauban now checks it on the looked-up type
  (BUG-20261118-19), and its client proxy of such a bean extends a class above the method, often `Object`, with the
  bean's interfaces (BUG-20261118-20).
- **Cause**: `VaubanBeanProvider.resolve` looked a normal-scoped bean up as its class; the registries read the
  annotations and type arguments on `instance.getClass()` (`FilterEntry`, `MessageBodyRegistry`,
  `ExceptionMapperRegistry`), which `FilterEntry` walked up to the `@Provider` class.
- **Fix**: `CassiniStackBuilderImpl` registers a provider with the class it asked for, and the registries read on that
  class (`FilterRegistry.register(Object, Class)`, `MessageBodyRegistry.addReader/addWriter(…, Class)`,
  `ExceptionMapperRegistry.register(Object, Class)`, `FilterEntry.of(Object, Class)`); an instance registered without
  a class keeps its own. `VaubanBeanProvider` looks a normal-scoped bean its class cannot type up as `Object`, the
  client proxy, and `getRequestBean` hands out the contextual instance when that proxy is no instance of the resource
  class. Review: `CdiBeanProvider` (Weld and other containers) does the same: the client proxy as `Object` for a
  provider, the contextual instance for a resource (Weld refuses an `Object` proxy of a class without an interface,
  "Proxied bean type cannot be java.lang.Object without an interface"); `FilterRegistry` reads a
  `ParamConverterProvider`'s `@Priority` on the registered class too. Review round 8: `contextualInstance` of both
  providers throws `ContextNotActiveException` when the bean's scope is inactive, as the proxy would on its first
  call, where it returned the proxy and Cassini injected `@Context` fields into it; `CassiniStack.Builder.provider`
  states that an instance is read on its own class.
- **Verification**: `stack-cassini-066-red.log` of the BUG-49 lane scratchpad, Vauban lane 5b7ddcd6 installed in
  `m2-bug49`: "Red run 1" (4 failures: 404 for 418, no stamp, 500 for 409, an empty body), "Red run 2" (2 errors, `Not
  managed by Vauban`), "Red run 3" (review: the low-priority converter converted behind a proxy; Weld's stack build
  threw `WELD-001480`). Green, `stack-cassini-066-dev.log`, "Dev run 2" (cassini-core, 705 tests), "Dev run 3"
  (cassini-cdi-vauban, 21 tests), "Dev run 4" and "Dev run 5" (cassini-core 706, cassini-cdi, cassini-it-weld 15).
  Review round 8: "Red run 4" (both providers returned the proxy on an inactive scope), "Dev run 6" (17 tests); then
  "Red run 5", every CASSINI-066 test against the final commit's tests with the main sources of its parent.

## BUG-20261123-52 — `SeBootstrap` on the Chappe transport listens on `127.0.0.1` whatever the configured host
- **Date**: 2026-11-23 — **Status**: FIXED in `02412c212`
- **Severity**: medium. An application started with `SeBootstrap.Configuration.builder().host("0.0.0.0")`, as the
  getting started page, the usage page and the README show, cannot be reached from another machine or a container.
- **Symptom**: with the Chappe transport (`ChappeRuntimeDelegate`), `host("0.0.0.0")` (or any other host) has no
  effect: the server listens on `127.0.0.1`, and the instance's configuration reports `localhost`.
- **Minimal repro**: `ChappeSeBootstrapTest.the_configured_host_is_the_address_the_server_listens_on`:
  `host("0.0.0.0").port(0)`, then `instance.unwrap(Server.class).localAddress()` is `/127.0.0.1:<port>`. Red before
  the fix.
- **Cause**: `ChappeSeBootstrapInstance` built its server with `.host("127.0.0.1")` and never read
  `SeBootstrap.Configuration.HOST`; `effectiveConfig` put `localhost` in place of the requested host.
- **Fix**: the server binds the requested host; `localhost`, the default of Jakarta REST §5.2, stays the loopback
  address `127.0.0.1` (the clients of `localhost` and `127.0.0.1` reach it whatever the name resolves to first, as
  CASSINI-049 requires for a free port). The instance's configuration reports the requested host.
  `ChappeSeBootstrapTest.the_default_host_listens_on_the_loopback_address` keeps the default. The JDK transport had
  the same fault: BUG-20261123-63.

## BUG-20261123-63 — `SeBootstrap` on the JDK transport ignores the configured host

- **Date**: 2026-11-23 — **Status**: FIXED in `47f1d88f0`
- **Severity**: medium. Found while fixing BUG-20261123-52.
- **Symptom**: with the JDK transport (`JdkHttpRuntimeDelegate`), `host("0.0.0.0")` has no effect: the server listens
  on `127.0.0.1` for a free port, and on every address for a port it is given, whatever the host; the instance's
  configuration reports `localhost`.
- **Minimal repro**: `JdkHttpSeBootstrapTest.the_configured_host_is_the_address_the_server_listens_on` (listened on
  `/127.0.0.1`) and `the_default_host_keeps_a_given_port_on_the_loopback_address` (listened on every address). Both
  red before the fix.
- **Cause**: `JdkSeBootstrapInstance` never read `SeBootstrap.Configuration.HOST`: a free port was bound on
  `127.0.0.1`, a given port through `JdkHttpAdapter.serve(int)`, on every address.
- **Fix**: the server binds the requested host for either kind of port, `localhost` being `127.0.0.1` as on the
  Chappe transport, and the instance reports the requested host. `JdkHttpAdapter.serve(int)`, which applications
  call directly, is unchanged.

## BUG-20261123-57 — The TCK script installs the branch into the shared `~/.m2`

- **Date**: 2026-11-23 (same bug in Foy, Peano, Ibarra, Bodoni, Champollion, Mansart, Kerckhoffs and Noether)
- **Status**: FIXED in `8fc6307a8`
- **Symptom**: `run-official-tck-restful-4.0.sh` ran `mvn -q install -DskipTests`, then the TCK, on the default local
  repository, `~/.m2/repository`, which every build and session of the machine shares: a run from a branch replaced
  the published Cassini snapshot there for every other build.
- **Minimal repro**: `OfficialTckScriptTest` (`cassini-tck`, `-Ptck`): the script, copied next to a `mvn` that logs
  its arguments, made its two Maven calls without `-Dmaven.repo.local`.
- **Cause**: the script predates the workspace rule "never install into `~/.m2` from a branch build".
- **Fix**: both Maven calls take
  `-Dmaven.repo.local=<Cassini folder>/.tck-repository -Dmaven.repo.local.tail=$HOME/.m2/repository`
  (`TCK_LOCAL_REPOSITORY` moves the first): the install and the run go there first and only read `~/.m2`, where the
  TCK nightly's earlier install of the component stays visible. The signature test reads the API jar from
  `cassini-tck/target/signature-api/` (copied by `maven-dependency-plugin` in `tck-official`) instead of a fixed
  `~/.m2` path, which a jar resolved into the private repository would miss. `.tck-repository/` is git-ignored.

## BUG-20261127-41 — a client call that gets no response tells its filters nothing; the telemetry CLIENT span never ends

- **Date**: 2026-11-27 (Vidocq/vidocq#686; the Humboldt side is BUG-20261102-03, the same bug in Cyrano)
- **Status**: FIXED (fix/client-span-on-failed-call)
- **Symptom**: with the Telemetry extension, a `cassini-client` call that gets no response (refused connection,
  timeout, I/O error, interrupt) produced no CLIENT span: Humboldt's response filter ends it, and the client runs the
  response filters only when there is a response.
- **Minimal repro**: `CallFailureListenerTest`: a request filter leaves a listener, the call goes to a closed port and
  throws a `ProcessingException`; nothing told the filters.
- **Cause**: Jakarta REST gives a client filter no callback for a call that fails.
- **Fix**: `CassiniInvocationBuilder.invoke` hands the failure of a call that ends before its response filters all ran
  (a request filter that throws, the transport, a response filter that throws) to the `Consumer<Throwable>` a request
  filter left under the request property `io.vidocq.rest.client.failure-listener`, the one Cyrano reads; once, before
  the caller (or the `Future` of an asynchronous call) receives it. What the listener throws is added to the failure as
  suppressed. No new public type.
- **Regression tests**: `CallFailureListenerTest` (5 tests); Humboldt's `FailedClientCallSpanTest` drives the client
  with the Telemetry filters.

## BUG-20261128-10 — `AsyncDisconnectTest` fails when the client closes before the resource registered its callbacks

- **Date**: 2026-11-28 (pull request build of Vidocq/vidocq#849, run 6265)
- **Status**: FIXED in the test (refactor/cassini-errorprone); the runtime behaviour is fixed under BUG-20261128-05
- **Symptom**: `connectionCallbackFiresWhenClientDisconnectsWhileSuspended` failed once on a loaded CI runner
  (`ConnectionCallback.onDisconnect should fire when the client closes ==> expected: <true> but was: <false>`), while
  the log shows the disconnect detected (`IOException: Client disconnected` from `Invoker.prepareAsyncResponse`). It
  passes in about 0.5 s on an idle machine.
- **Minimal repro**: a client that sends `GET /async/suspend` and closes its socket before `AsyncResource.suspend`
  ran `ar.register(ConnectionCallback)`. The test slept 400 ms between the two, and the first request of the test class
  can take longer than that on a slow runner.
- **Cause**: `Invoker.prepareAsyncResponse` arms the disconnect watch before the resource method runs. A disconnect
  seen before the method registers its `ConnectionCallback` fires the callbacks registered so far, none, then releases
  the response. A callback registered after that never runs. Jakarta REST does not say whether it should.
- **Fix**: `AsyncResource.Events` gains a `suspended` latch, counted down once `suspend` has registered its
  callbacks. The test waits on it, up to 10 s, before it closes the socket, instead of sleeping 400 ms. Firing a
  `ConnectionCallback` registered after the disconnect would be a runtime change; it is left to a decision of its own.
- **Regression test**: the same test, 15 runs in a row locally without a failure.

## BUG-20261128-05 — A `ConnectionCallback` registered after the client disconnected never runs

- **Date**: 2026-11-28
- **Status**: FIXED (fix/cassini-late-connection-callback)
- **Symptom**: a resource method that registers a `ConnectionCallback` on its `AsyncResponse` (any `register` form,
  class or instance) after the transport saw the client go away never has `onDisconnect` called: the callback waits
  for a disconnect that already happened. A second disconnect notice would also have run the callbacks registered
  before it a second time.
- **Minimal repro**: `AsyncConnectionCallbackTest`: `fireDisconnect()`, then `register(callback)` (instance, class,
  several instances); and 16 registrations racing one `fireDisconnect()` on virtual threads, each callback must run
  exactly once.
- **Cause**: `CassiniAsyncResponseImpl.fireDisconnect()` ran the list of callbacks registered at that moment and kept
  no trace of the disconnect, so `register` only added to the list (BUG-20261128-10 is the flaky test it caused).
- **Fix**: decision of the maintainer: a `ConnectionCallback` registered after the disconnect runs at its
  registration, once, with this `AsyncResponse`; the ones registered before still run once. The disconnect flag and
  the pending list share one lock: `fireDisconnect` sets the flag and takes the list, `register` adds to the list
  only while the flag is clear and otherwise runs the callback, so a registration racing the disconnect is neither
  lost nor run twice. The callbacks run outside the lock; a second `fireDisconnect` does nothing.
- **Regression test**: `AsyncConnectionCallbackTest` (5 tests, the race one repeated 50 times).

## BUG-20261129-02 — `-Ptck` without `tck-official` fails `CassiniHarnessSmokeTest` with an `InaccessibleObjectException`

- **Date**: 2026-11-29
- **Status**: FIXED (fix/cassini-tck-profile)
- **Symptom**: `./mvnw -Ptck -pl <cassini>/cassini-tck test`, an entry point the workspace `AGENTS.md` lists, fails
  `CassiniHarnessSmokeTest.harnessServesPing`: `Unable to make public java.lang.String ...PingResource.pong()
  accessible: module io.vidocq.cassini.tck does not "exports io.vidocq.cassini.tck" to module io.vidocq.cassini.core`.
  The script's smoke test (`-Ptck,tck-official`) passes.
- **Minimal repro**: on `main` at 461025e34, the command above, with the upstream modules installed.
- **Cause**: `tck-official` runs surefire on the class path (`useModulePath=false`); without it surefire runs the
  tests on the module path, patched into `io.vidocq.cassini.tck`, whose test package is not open to Cassini.
  `ResourceScanner.accessible` calls `setAccessible` on each resource method, and `CassiniTestHarness` instantiates
  the resource class reflectively (its second failure once the first was granted).
- **Fix**: the default surefire configuration of `cassini-tck` opens `io.vidocq.cassini.tck` to
  `io.vidocq.cassini.core` and `io.vidocq.cassini.testing` (`--add-opens` in its `argLine`), as an application opens
  its resource package; `tck-official` keeps its own `argLine` and the class path.
- **Regression test**: `CassiniHarnessSmokeTest` under `-Ptck` alone (3 tests green) and under `-Ptck,tck-official
  -Dtest=CassiniHarnessSmokeTest` (green).

## BUG-20261204-01 — Request text becomes a `BigDecimal` or a `BigInteger` without a length bound

- **Date**: 2026-12-04
- **Status**: FIXED (fix/cassini-number-text-bound)
- **Symptom**: (1) a `text/plain` entity of type `BigDecimal`, `BigInteger` or `Number`, and a path, query, matrix,
  form, header or cookie value of the first two types, were converted whatever their length; the conversion grows
  faster than the length (JDK 25, alone: about 0.1 s for 100 000 digits, 1.8 s for 400 000). (2) The message of the
  exception for a refused value repeated the whole of it (the `text/plain` reader, `Integer` and `Long` parameters,
  a `String` constructor throwing a checked exception such as `java.net.URI`), so an `ExceptionMapper` that answers
  with the message sent it back. The default answer, without such a mapper, has no body.
- **Minimal repro**: `RequestNumberBoundTest`, `CassiniResourceProcessorTest`.
- **Cause**: no bound before `new BigDecimal(text)` / `new BigInteger(text)`, which the `text/plain` reader called, the
  parameter converter reached through the `String` constructor, and both adapter generators (the processor and the
  runtime one, also used by the Maven plugin) inlined for `@*Param` fields.
- **Fix**: `RequestText` refuses a text longer than 1000 characters (system property
  `io.vidocq.cassini.maxNumberLength`, the limit of Champollion) as one that is no number; the reader and
  `ParamValueConverter` convert through it, and the generators no longer inline these two types. Exception messages
  keep the first 200 characters of a refused value or of the message about it.
- **Open**: adapters generated by an older build keep converting these fields without the bound until regenerated.
  XML entities are converted by the JAXB implementation, which Cassini does not bound.

## BUG-20261204-14 — The multipart/form-data reader takes time quadratic in the body

- **Date**: 2026-12-04
- **Status**: FIXED (fix/cassini-multipart-linear)
- **Symptom**: reading a `multipart/form-data` body as `List<EntityPart>` took time that grows with the square of
  its length. A body without CRLF (`--B` followed by `x--B` repeated) made every part look for the end of its
  headers up to the end of the body, and the loop then moved on by four bytes: 1 MiB did not finish in 10 seconds,
  and the 10 MiB Chappe default would keep a core busy for tens of minutes, on any endpoint that takes
  `List<EntityPart>`, before any authentication the method itself does. The delimiter search also compared the whole
  boundary at every byte, and the client chose the boundary up to the size of its headers. Nothing bounded the parts
  or the header lines of a body. A part with nothing between two delimiters (`--B` CRLF CRLF `--B--`) failed with a
  `NegativeArraySizeException` (500).
- **Minimal repro**: `MultipartFormDataProviderTest#aBodyWithoutLineBreaksIsParsedInLinearTime` (256 Ki parts, no
  CRLF) and `#aPartWithNothingBetweenTwoDelimitersIsDropped`.
- **Cause**: `PartHeaders.read` searched a CRLF from the start of a part to the end of the body, not to the
  delimiter that ends the part; `indexOf` was a naive search; no limit on the boundary, the parts or the header
  section of a part.
- **Fix**: `MultipartFormDataProvider.parse` finds each delimiter with a Knuth-Morris-Pratt search, which reads each
  byte once, then reads the header lines of the part only before that delimiter: a part whose headers do not end
  there is dropped. Limits: a boundary of 70 characters at most (RFC 2046, else 400), 1000 parts
  (`io.vidocq.cassini.multipart.maxParts`) and 8192 bytes of header section per part
  (`io.vidocq.cassini.multipart.maxPartHeaderSize`), else 413. Transport padding after a delimiter is skipped; only
  one line end after it is, where every CR and LF was. Measured on the test JVM: 10 MiB without CRLF in 12 to 17 ms
  without the part limit, and 10 MiB of `-` against a 70-character boundary of `-` in 13 to 14 ms.
- **Open**: the reader still reads the whole body into memory before parsing it (bounded by the transport's request
  size).

## BUG-20261204-42 — `SeBootstrap` on the JDK transport ignores `rootPath` and `@ApplicationPath`

- **Date**: 2026-12-04 (Vidocq/vidocq#937)
- **Status**: FIXED (fix/cassini-standalone-transports)
- **Symptom**: with `cassini-jdk-http`, `@ApplicationPath("/api")`, `@Path("/hello")` and `rootPath("/root")`, the
  resource answered at `/hello` and `/root/api/hello` was a 404; `UriInfo.getBaseUri()` had no path. With
  `cassini-chappe` the addresses were the right ones, with two errors of their own: the prefix was compared character
  by character, so `/root/apihello` reached the resource too, and `rootPath("/root")` with `@ApplicationPath("/")` gave
  the base URI `http://localhost/root//`.
- **Minimal repro**: `JdkHttpSeBootstrapTest.the_root_path_and_the_application_path_prefix_every_route` (404), and on
  both transports `a_path_that_only_starts_with_the_characters_of_the_prefix_is_not_served` and
  `an_application_path_of_a_slash_adds_nothing_to_the_root_path`.
- **Cause**: `JdkSeBootstrapInstance` never read `ROOT_PATH` nor the annotation. Each transport carried its own copy of
  the bootstrap, and only the Chappe one had the prefix.
- **Fix**: `TransportRuntimeDelegate` (`cassini-core`, internal) is the bootstrap of both transports, which only start
  their server; `BootstrapSettings` reads the configuration once and `PathPrefix` computes the prefix and takes it off a
  request path, up to a path segment. `JdkHttpAdapter` answers 404 outside its context path, for the applications that
  call it directly too. The request the Chappe transport passes on below a prefix is a `ForwardingRequest`: the disconnect
  watch, the TLS session and the trailers were lost behind a prefix.
- **Regression tests**: the three tests above, `PathPrefixTest`, `TransportRuntimeDelegateTest`.

## BUG-20261204-40 — `SeBootstrap` with `protocol("HTTPS")` serves plain HTTP

- **Date**: 2026-12-04 (Vidocq/vidocq#935)
- **Status**: FIXED (fix/cassini-standalone-transports)
- **Symptom**: an application started with `protocol("HTTPS")` and an `sslContext` answered plain HTTP requests and
  failed every TLS handshake, on both transports and without a log line, while `instance.configuration().baseUri()`
  gave an `https` URI. Any other protocol (`FTP`) was served as HTTP too.
- **Minimal repro**: `ChappeSeBootstrapHttpsTest` and `JdkHttpSeBootstrapHttpsTest`: the plain HTTP request was answered
  200, the TLS client failed (`Unsupported or unrecognized SSL message` with Chappe, no answer with the JDK server).
- **Cause**: neither transport read `PROTOCOL`, `SSL_CONTEXT` and `SSL_CLIENT_AUTHENTICATION`. `JdkHttpExchange.isSecure`
  looked for the scheme of the request URI, which has none.
- **Fix**: `BootstrapTls` reads the three properties for both transports. HTTPS is served with the given context, or
  `SSLContext.getDefault()` as the Jakarta REST API says, by Chappe's `tls(SSLContext, ClientAuth)` or the JDK's
  `HttpsServer`. `NONE`, `OPTIONAL` and `MANDATORY` are `ClientAuth.NONE`, `WANT` and `NEED`: with `OPTIONAL`, a client
  without a certificate is accepted, one whose certificate the context does not trust is refused in the handshake.
  An unknown protocol, a property of another type, and a context that is not initialized or has no certificate fail the
  start with an `IllegalArgumentException`. A context tells nothing about its key managers, so the start answers the
  first message of a TLS client in memory: a key manager that picks a certificate only for a server name the client
  sends is refused too, unless that name is the configured `host`. `null` given to the configuration builder is the
  default value, as its Javadoc says (`sslContext(null)` failed `build()` with a `NullPointerException`).
- **Regression tests**: `ChappeSeBootstrapHttpsTest` and `JdkHttpSeBootstrapHttpsTest` (7 tests each),
  `TransportRuntimeDelegateTest`.

## BUG-20261204-41 — `SeBootstrap` does not find `cassini-jdk-http` on the class path

- **Date**: 2026-12-04 (Vidocq/vidocq#936)
- **Status**: FIXED (fix/cassini-standalone-transports)
- **Symptom**: on the class path, `SeBootstrap.start` failed with `Provider for jakarta.ws.rs.ext.RuntimeDelegate cannot
  be found` when `cassini-jdk-http` was the only Cassini transport, and with `SeBootstrap requires a transport adapter`
  when `cassini-client` or `cassini-servlet` was there too. The second failure also happened with `cassini-chappe`
  behind one of these two.
- **Minimal repro**: `SeBootstrapOnTheClassPathTest`, which starts an application from class paths of its own, and
  `ClassPathServicesTest` (`cassini-architecture-tests`).
- **Cause**: (1) the module declared its delegate in `module-info.java` only, which the class path ignores. (2)
  `RuntimeDelegate.getInstance()` takes the first delegate found, and those of `cassini-client` and `cassini-servlet`
  have no server: whether the application started depended on the order of the jars. (3) The start ran on a thread of the
  common pool, whose context class loader is the one of the JVM: an application in a class loader of its own did not find
  the Cassini stack.
- **Fix**: `META-INF/services/jakarta.ws.rs.ext.RuntimeDelegate` in `cassini-jdk-http`; it was the only gap, and
  `ClassPathServicesTest` now checks every `provides` of the shipped modules. A delegate without a server looks up the
  transport and hands the start over to it. The start runs on a virtual thread, which keeps the caller's context class
  loader.
- **With both transports on the class path**: the first one starts. Before, `cassini-chappe` always did, the other one not
  being found. `RuntimeDelegate.setInstance` chooses; the system property `jakarta.ws.rs.ext.RuntimeDelegate` does not:
  the Jakarta REST API reads it only when it finds no service.
- **Regression tests**: the two above, `TransportLookupTest` and
  `TransportRuntimeDelegateTest.the_start_keeps_the_context_class_loader_of_its_caller` (`cassini-core`).

## BUG-20261204-13 — Security annotations on a resource method that inherits its JAX-RS annotations are ignored

- **Date**: 2026-12-04
- **Status**: FIXED (fix/cassini-implementing-method-security)
- **Severity**: high (authorization bypass)
- **Symptom**: when a resource method takes its JAX-RS annotations from the interface or superclass method it
  implements (§3.6), a `@RolesAllowed`, `@DenyAll` or `@NameBinding` annotation placed on the implementation only had
  no effect: the method ran for any caller. `ResourceInfo.getResourceMethod()` named the interface method.
- **Minimal repro**: `InheritedResourceMethodBindingTest` (cassini-core), `RolesAllowedEnforcementTest` (cervantes-jaxrs).
- **Cause**: every route source (`ResourceScanner.resourceMethods`, `RouteRegistry`) keeps the annotated declaration as
  the route's `javaMethod`, and that method alone was handed to the `DynamicFeature`s (`FilterRegistry.configure`) and
  read for the name bindings of filters and interceptors (`Invoker`, `ResponsePipeline`).
- **Fix**: `ResourceMethod.implementationMethod` is the method of the resource class that the request runs.
  `ResourceInfo` names it (as Jersey and RESTEasy do), and the name bindings of both methods bind filters and
  interceptors. Cervantes' `RolesAllowedDynamicFeature` falls back to the inherited declaration when the
  implementation carries none of `@DenyAll`, `@RolesAllowed` and `@PermitAll`, so an annotation on the interface
  method keeps working.
- **Sub-resource locators**: this fix covered the routes of a resource class. On a route a sub-resource locator leads
  to, the annotated method stayed the one the features saw: BUG-20261205-100, fixed.

## BUG-20261205-98 — A resource class that implements a generic interface has no route

- **Date**: 2026-12-05
- **Status**: OPEN
- **Module**: `cassini-core` (`ResourceScanner.annotatedMethod`), and the same rule in `cassini-processor`
- **Symptom**: `@Path("gen") class StringCrud implements CrudApi<String, String>`, the interface carrying
  `@PUT @Path("items") String put(T body)` and `@GET @Path("items/{id}") String get(@PathParam("id") K id)`: both
  requests answer 404. Jersey and RESTEasy serve them. It fails closed: no method runs.
- **Minimal repro**: `GenericInterfaceResourceTest` (`PUT /gen/items`, `GET /gen/items/7`), red, on the branch of the fix.
- **Cause**: §3.6 lookup by exact parameter types. The class declares `put(String)`, the interface `put(Object)` after
  erasure: `annotatedMethod` does not find the annotated method, and the bridge `put(Object)` is left out of the
  resource methods because its twin is listed. The method is not a resource method.
- **Fix to do**: tie the method to the one it overrides through the class's bridge of the same name and arity, and read
  the parameter types of the implementation (the body is a `String`, not an `Object`), in the scanner and in the
  processor's rule (CASSINI-035).

## BUG-20261205-100 — Security annotations on a sub-resource reached through a locator are ignored

- **Date**: 2026-12-05
- **Status**: FIXED (`fix/resource-binding-locators`)
- **Severity**: high (authorization bypass)
- **Symptom**: a sub-resource locator returns an object whose class implements or overrides the resource method with
  a `@RolesAllowed`, a `@DenyAll`, a marker a `DynamicFeature` reads, or a `@NameBinding`, the JAX-RS annotations being
  on an interface or a superclass (§3.6). The annotation had no effect, and the method ran for any caller, when the
  locator is declared to return `Object`, an interface or an abstract class, or a class whose subclass it returns. A
  Vauban client proxy or intercepted subclass of the returned bean hid it too. BUG-20261204-13 fixed the same flaw on
  the routes of a resource class only.
- **Minimal repro**: `LocatedImplementationBindingTest` (cassini-core): `GET /loc/iface/secret` answered 200 where the
  implementation denies it, and the response filter bound on the implementation did not run.
- **Cause**: the implementation method of a route was decided once, from the type the scan saw: the type a static
  locator declares, or, on the dynamic path (`Object`), the annotated method itself, to step over a client proxy whose
  overrides carry no annotation.
- **Fix**: `ResourceMethod.onInstanceOf` decides it at the request, on the object the locator chain returned: the
  class behind it (`classBehind` sets aside a final `<Bean>_ClientProxy`, a `<Bean>$$Intercepted`, a Weld `$$_Weld`
  class, a synthetic class) and the method of that class that implements or overrides the route's method. Both paths
  (`Invoker.walkStaticLocators`, `DynamicLocatorDispatch.dispatchOnInstance`) run the dynamic features for it, once per
  class and method, and publish its route before the post-matching filters: `ResourceInfo`, the features and the name
  bindings see it.
- **Fix, second part (found by an independent review of the first)**: the route on the returned object replaced the
  route of the declared type, so what that type carried was lost: a class-level `@NameBinding` that is not
  `@Inherited`, a class-level marker a feature reads through `getResourceClass()`, a binding on the declared method that
  the returned subclass overrides without annotation, and the filters the features registered for the declared type at
  startup. An application subclass, an anonymous class or a proxy of another container dropped them. The route on the
  object now keeps, in `ResourceMethod.boundAlsoBy`, every class from the returned one up to the declared type, the
  classes `classBehind` set aside included, with the method of each that implements the route's method. The dynamic
  features run for each, and a filter or interceptor applies if any of them binds it (`FilterEntry.appliesTo(route)`):
  a located route never binds fewer filters than the declared type did. `LocatedDeclaredTypeBindingTest` (7, red 6 of
  7 on the first part) and `LocatedClientProxyBindingTest` (cassini-it-vauban, real `<Bean>_ClientProxy` and
  `<Bean>$$Intercepted` objects, red 5 of 6 on `main`).
- **Not covered**: a client proxy that does not extend its bean class (a bean with a `final` method, Vauban
  BUG-20261118-20) gives no class to read; the route keeps the annotated method there, as before. On a resource class
  reached without a locator, a leaf class that overrides, without annotation, a method of a middle class that carries
  one: the leaf's method is the one the request runs, and Java does not inherit method annotations; Jersey and RESTEasy
  behave the same.

## BUG-20261205-80 — The interface of a REST client is served as a resource of the application

- **Date**: 2026-12-04
- **Status**: FIXED (`fix/cassini-client-interfaces`)
- **Module**: `cassini-cdi` (`BeansByClass`), used by `VaubanBeanProvider` and `CdiBeanProvider`
- **Symptom**: an application that injects a REST client (`@RegisterRestClient`) has the paths of its interface among
  its own routes (`GET /{x} LabClient#get`). When the package of the interface is not exported to Cassini, it does not
  start (`InaccessibleObjectException`).
- **Minimal repro**: `ClientInterfaceIsNoResourceTest` (Vauban), `WeldClientInterfaceTest` (Weld): a synthetic bean
  whose bean class is an interface with `@Path`.
- **Cause**: a class with `@Path` among the bean classes was a resource. The extension of a REST client registers
  `addBean(<the interface>)` where the extensions run at start. In a packaged application it registers
  `addBean(Object.class).type(<the interface>)`, which hid the bug there.
- **Fix**: an interface is no resource class: `BeansByClass.beanClasses()` leaves it out. A class that implements an
  interface with `@Path` is a resource as before.

## BUG-20261207-01 — A locator returning `Object` hides the class-level security of a client-proxied sub-resource

- **Date**: 2026-12-07
- **Status**: FIXED (fix/cassini-locator-proxy-class)
- **Severity**: medium (authorization bypass; vidocq-security-scans#117, scan finding `20261203-F26`)
- **Symptom**: a sub-resource locator that returns `Object` and hands back a CDI client proxy of a bean whose class
  carries `@RolesAllowed`, `@DenyAll` or a `@NameBinding`, with no such annotation on its methods: the method ran for
  any caller, and the bound filters did not run. A locator that declares the bean type was not affected, nor a
  method-level annotation (BUG-20261205-100).
- **Minimal repro**: `LocatedClassLevelBindingTest` (one bean class per locator, so that no path configures the method
  another reaches).
- **Cause**: the dynamic path scans the class of the returned object, the proxy, so its route has the proxy as
  resource class and the bean's method as implementation. `ResourceMethod.onInstanceOf` returned that route unchanged
  when the runtime class was its resource class and the method its implementation, without checking that the class was
  one a container generated: `ResourceInfo.getResourceClass()` and the name bindings kept reading the proxy, whose class
  carries no annotation.
- **Fix**: `onInstanceOf` keeps the route only when the object is of its resource class and that class is no generated
  one (`classBehind` returns it); otherwise the route moves to the bean class, as on the typed path.

## BUG-20261208-01 — The JDK transport writes the request method raw into its error lines

- **Date**: 2026-12-08
- **Status**: FIXED (fix/cassini-jdk-log-method)
- **Severity**: low (log forging, CWE-117; vidocq-security-scans#118, scan finding `20261203-F29`)
- **Symptom**: `JdkHttpAdapter.failed` (a response that cannot be written, a response header refused) and
  `JdkHttpExchange.openForStreaming` (a response header refused before streaming) wrote the request method into their
  ERROR line as the client sent it, next to the path, which they escape.
- **Minimal repro**: `JdkHttpAdapterFailureTest.the_failure_line_carries_the_method_escaped` and
  `the_streaming_refusal_line_carries_the_method_escaped`: a method holding a TAB, on a raw request line.
- **Cause**: the method was concatenated as is; only the path went through `ResponseHeaders.printable`.
- **Impact checked**: the JDK 25 server answers 400 itself to a method that holds CR, LF or ESC, before any handler
  runs, so no log line could be forged through this transport; it lets a TAB through.
- **Fix**: both lines pass the method through `ResponseHeaders.printable`, as they do the path: quoted, every char
  outside printable ASCII escaped.

## BUG-20261208-02 — A request could hand its `@Context` values to the provider another request was running

- **Date**: 2026-12-08
- **Status**: FIXED (fix/cassini-context-proxies)
- **Severity**: medium (authorization bypass, identity or data across users; vidocq-security-scans#122, scan findings
  `20261203-F8` and `F9`)
- **Symptom**: on every request, `Invoker.injectProviderContexts` wrote objects bound to that request (`ResourceInfo`,
  `HttpHeaders`, `UriInfo`, `Request`, `SecurityContext`, `ResourceContext`) into the `@Context` fields of the one
  instance of each filter, interceptor and entity provider. A request that ran between the injection and the
  provider's read gave it its own values: an authorization filter reading `@Context ResourceInfo` judged a request by
  another's method.
- **Minimal repro**: `SharedProviderContextTest`, which forces the interleaving: request A, to a denied method, waits
  inside the filter while request B, to an open one, runs through it; A's filter then read B's method and let A in.
- **Cause**: the provider fields held per-request objects, which Jakarta REST 4.0 §9.1 forbids for a singleton: an
  injected value must resolve the request being processed.
- **Fix**: a provider's `@Context` fields get one object per type for the whole application (`ProviderContexts`, and
  `FieldInjector.CURRENT_RESOURCE_INFO`), which resolves on each call what the provider runs for: the match and the
  exchange `injectProviderContexts` records in the request's own `RequestScope`, so that no request can change them for
  another, and a response filter with no matched method still sees none (§6.7.1, CASSINI-054). Used outside a request,
  a value fails instead of answering for another one. `Providers`, `Application` and `Configuration` do not depend on
  the request and are unchanged.
- **Open**: the `@Context` and `@*Param` fields of singleton resources (`Application.getSingletons()`,
  `@ApplicationScoped`, `@Singleton`) are still written per request (`20261203-F10`, `F16`): a separate fix
  (BUG-20261208-03). A
  `@Context ContainerRequestContext` field in a provider, which Jakarta REST does not define, still gets a per-request
  value.

## BUG-20261208-03 — A request could read the `@Context` and `@*Param` values of another in a shared resource

- **Date**: 2026-12-08
- **Status**: FIXED (fix/cassini-singleton-resources)
- **Severity**: medium (identity or data across users; vidocq-security-scans#123, scan findings `20261203-F10` and
  `F16`)
- **Symptom**: on every request, `Invoker.injectResourceFields` wrote that request's `@Context` objects (`HttpHeaders`,
  `SecurityContext`, `UriInfo`, ...) and its `@*Param` values into the fields of the resource instance, even when
  concurrent requests share that instance: an `Application.getSingletons()` resource, an `@ApplicationScoped` or
  `@Singleton` bean. A request that ran between the injection and the method's read gave it its own values, and a
  `@*Param` field kept the value of a previous request that the current one did not send. `ParamExtractor.application`
  did the same to the deployment's `Application`, `@*Param` fields included.
- **Minimal repro**: `SharedResourceFieldsTest`, which forces the interleaving: request A waits inside the method of a
  singleton resource while request B runs through it; A then read B's `X-User` header. A request without `?who=` read
  the `who` of the previous request.
- **Cause**: the injection assumed a resource made for each request (`FieldInjector`'s Javadoc said so); Jakarta REST
  4.0 §9.1 requires a value injected into an object that outlives the request to resolve the request being processed,
  and §3.2 supports `@*Param` fields only on per-request resources.
- **Fix**: `Invoker` tells a shared resource apart when a request first reaches its class: one of the
  `Application.getSingletons()` instances or of the providers that are also resources, or a bean the bean provider
  keeps longer than one request (`BeanProvider.sharedAcrossRequests`, a default method answering `false`;
  `VaubanBeanProvider` and `CdiBeanProvider` answer from the bean's scope, any but `@RequestScoped` and `@Dependent`).
  Not at boot: resolving the beans then made Vauban load at start the client proxies the first requests were to load,
  which `AppLayerBrokenSourcesIT` (dev mode, `-Dvidocq.dev.preloadClasses=false`) caught. Their `@Context` fields get
  the objects of `ProviderContexts`, one per type for the whole application, which resolve the request whose resource
  method is processed (`Holder.RESOURCE`: the request's match, not what the last provider was injected for); used
  outside a request, they fail. Their `@*Param` and `@BeanParam` fields are left alone, and a warning names them once
  per class, at its first request (§3.2). The `Application` gets the same shared injection.
- **Open**: a `ResourceFactory` decides the lifetime of what it creates and is not asked. An object a sub-resource
  locator returns and a `@Context ContainerRequestContext` field: see BUG-20270101-150.
- **Open**: an object a sub-resource locator returns gets its `@Context` fields per request, as the locator's caller
  cannot tell whether it is shared. A `@Context ContainerRequestContext` field, which Jakarta REST does not define for
  resources, still gets a per-request value. A `ResourceFactory` decides the lifetime of what it creates and is not
  asked (fixed later, below).
- **Fixed later (fix/cassini-factory-shared-resource)**: a `ResourceFactory` decides the lifetime of what it creates
  and is not asked, so an instance it hands out that concurrent requests share was written per request. The stack now
  remembers, weakly, the last instance the factory made of each resource class: one it makes again is shared, and from
  that request its `@Context` fields get the values of `ProviderContexts`, its `@*Param` fields are left alone and a
  warning names them (`Invoker.setObservedSharedResources`, `FactorySharedResourceTest`). The first request that meets
  the instance, which cannot know it is shared, keeps the values it injected until a later request replaces them.

## BUG-20261209-143 — A dot segment reached a resource that the container in front had mapped elsewhere

- **Date**: 2026-12-09
- **Status**: FIXED (fix/cassini-dot-segments)
- **Severity**: medium (access control bypass; vidocq-security-scans#124, scan finding `20261203-F17`)
- **Symptom**: Cassini routed the raw request path, where a template variable (`[^/]+`) matches `..`. A servlet
  container, a reverse proxy or a gateway in front resolves the dot segments first, percent-encoded ones and those
  with parameters included (Foy's `RequestPaths.canonicalize`), and decides its mapping and its security constraints
  on what remains: `DELETE /api/admin/../users/42` passed a constraint on `/api/admin/*` as `/api/users/42`, and
  Cassini ran the method of `admin/{tenant}/users/{id}` with `tenant=".."`. `cassini-servlet` takes the raw
  `getRequestURI()`, so the default servlet deployment of the runtime (Foy with `cassini-servlet`) was exposed.
- **Minimal repro**: `DotSegmentRoutingTest`, `CassiniServletTest.aDotSegmentTheContainerResolvesIsRefused`.
- **Cause**: nothing between the transports and `UriRouter` looked at dot segments; `UriRouter.normalize` only drops a
  trailing `/`, and `stripMatrixParams` turns `..;x` into `..`.
- **Fix**: `DefaultCassiniHttpAdapter.respond` refuses with 400 (`BadRequestException`, which an `ExceptionMapper`
  sees), before any route is tried and after the pre-matching filters, a path with a segment `.` or `..`, also when
  the dots are percent-encoded, when it carries parameters, or when an encoded slash or backslash (`%2F`, `%5C`, `\`)
  cuts it, as some proxies decode them (`DotSegments`, one pass over the path). A segment that only holds dots among
  other characters (`..a`, `...`) and an encoded slash elsewhere are still served. Jakarta REST 4.0 §3.7.1 asks to
  normalise rather than refuse; refusing keeps Cassini from routing to a resource another component did not see.

## BUG-20261210-36 — A route template with several variables in one segment backtracked for minutes

- **Date**: 2026-12-10
- **Status**: FIXED (fix/cassini-route-backtracking)
- **Severity**: medium (denial of service before any filter or authentication; vidocq-security-scans#135, scan
  finding `20261203-F24`)
- **Symptom**: `UriTemplate` compiled every variable into a greedy `[^/]+` group of one `java.util.regex` pattern,
  and the router tries every template of the request's method. With several variables in one segment, a path that
  does not match made the regex backtrack cubically: `/reports/{year}-{month}-{day}` against `/reports/` followed by
  dashes took 65 ms at 500 characters, 531 ms at 1,000 and about 300 s at 8,150, the HTTP/1.1 bound of Chappe. A
  handful of unauthenticated requests kept every carrier thread busy. A template with expressions of its own
  (`{a:.+}-{b:.+}`) did the same.
- **Minimal repro**: `UriTemplateBacktrackingTest`.
- **Cause**: the regex engine backtracks over every split of the segment between the variables before it gives up.
- **Fix**: a template whose variables all take the default expression is matched without the regex. A variable
  never spans a `/`: the path must have as many segments as the template, and each segment is matched on its own by
  one pass per piece, from the last, which records where the rest of the segment matches; the values are then taken
  from the left, each the longest that lets the rest match, as the greedy regex does. A differential test checks the
  result against the former regex on 240,000 paths. A template with an expression of its own keeps the regex, over a
  `CharSequence` that allows 64 reads per character (plus 4,096): past that, the template does not match. A match
  reads each character a few times.

## BUG-20261214-01 — A form body with millions of fields kept about 30 times its size in memory

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-form-field-limit)
- **Severity**: medium (denial of service before authentication; vidocq-security-scans#133, scan finding
  `20261203-F27`)
- **Symptom**: `FormDecoder` split a whole `application/x-www-form-urlencoded` body on `&` and kept a map entry and a
  list for each name, cached on the exchange; no field count was bounded, in Cassini, Chappe or Foy (Foy's bound
  covers `getParameter` only). Measured on a 10 MiB body, within Chappe's default limit: 1.7 to 2 million distinct
  names retained 314 to 363 MB. A few concurrent requests to any form endpoint, the runtime's included, exhausted the
  heap before authentication.
- **Minimal repro**: `FormFieldLimitTest`.
- **Cause**: the decoder bounded neither the fields of a body nor the work done before it kept them.
- **Fix**: a form body holds at most 1000 fields (`io.vidocq.cassini.form.maxFields`), counted in one pass with
  `indexOf('&')` before each is kept; one more is a `413`, as for the parts of a multipart body. The `@FormParam`
  readers of `FieldInjector` and `ParamExtractor` no longer turn that `413` into their `400`. A query string, which the
  request target bounds, goes through `FormDecoder.parse` and is not counted.

## BUG-20261214-02 — A request method in another case ran the method of its upper-case name

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-method-case)
- **Severity**: medium (access control bypass; vidocq-security-scans#125, scan finding `20261203-F22`)
- **Symptom**: `UriRouter.matchAll` matched the request method with `equalsIgnoreCase`, as did the `HEAD` and
  `OPTIONS` handling of `DefaultCassiniHttpAdapter` and `DynamicLocatorDispatch` and the safe-method test of
  `CassiniRequest`'s preconditions. `delete /items/42` ran the `@DELETE` method, while a servlet container's security
  constraint listing `DELETE` (Tomcat compares the method exactly) or a filter comparing the method let it through as
  another method; `ContainerRequestContext.getMethod()` gave `delete`. `cassini-servlet` on a container that keeps the
  case and `cassini-jdk-http` pass the method as sent; Chappe refuses a method that is no exact token since
  BUG-20261205-104, so the runtime was not exposed.
- **Minimal repro**: `MethodCaseRoutingTest`.
- **Cause**: RFC 9110 §9.1 makes a method name case-sensitive; the comparisons ignored the case.
- **Fix**: every comparison of the request method is exact: a method in another case finds no route and gets a
  `405` with the `Allow` header of the path; only `HEAD` falls back on a `@GET` method and only `OPTIONS` gets the
  automatic answer. The transports still pass the method as sent: upper-casing it there would re-create the bypass,
  the container having decided on the original spelling.

## BUG-20261214-03 — The caches of parsed media types kept hundreds of megabytes of request headers

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-media-type-cache)
- **Severity**: medium (denial of service before authentication; vidocq-security-scans#134, scan finding
  `20261203-F12`)
- **Symptom**: `MediaTypes.parse` and `parseList` kept up to 1024 parsed values each, keyed on the raw
  `Content-Type` and `Accept` of the request, with no bound on the size of an entry; `Invoker.negotiate` parses both
  before any post-matching filter. Measured on Chappe HTTP/1.1 (8 KiB of headers): an `Accept` of distinct media types
  retained about 472 KB, and the two caches filled held about 736 MB after about 17 MB of requests; on
  `cassini-jdk-http` (380 KiB of headers) one request pinned about 22 MB. The base URIs of `CassiniUriInfo`, keyed on
  the `Host` of the request, had the same bound on their count only (256 entries).
- **Minimal repro**: `ClientValueCacheTest`.
- **Cause**: the caches were bounded by their count, not by the size of what a client puts in an entry.
- **Fix**: a value longer than 256 characters is parsed each time it comes and kept by no cache, nor are the media
  types of such an `Accept`; so is a base URI whose key is longer. The values of a deployment and of real clients are
  shorter and stay cached; the caches of `@Produces` and `@Consumes` values, keyed on what the deployment declares, are
  unchanged.

## BUG-20261214-04 — Set-Cookie dropped SameSite and Expires, and a ";" in data added attributes

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-set-cookie)
- **Severity**: medium (lost cross-site protection, cookie attribute injection; vidocq-security-scans#129, scan
  findings `20261203-F14` and `F34`)
- **Symptom**: `CassiniRuntimeDelegate.NewCookieDelegate.toString` wrote `Version`, `Path`, `Domain`, `Max-Age`,
  `Comment`, `Secure` and `HttpOnly`, never `SameSite` nor `Expires`, and `fromString` read neither: a cookie the
  application marked `SameSite=Strict` left without the attribute, and the browser applied its default. The name was
  written as it was, and the value, `Path`, `Domain` and `Comment` were quoted when they held a space, `;` or `,`,
  without escaping a `"`; a user agent splits `Set-Cookie` on `;` whatever the quotes (RFC 6265 §5.2), so a `;` in data
  added `Domain`, `Path`, `Max-Age` or `SameSite` attributes. `CookieDelegate` wrote a `Cookie` the same way.
- **Minimal repro**: `SetCookieHeaderTest`.
- **Cause**: the serializer followed RFC 2109 quoting, which user agents do not honour, and predated `SameSite` in
  Jakarta REST 3.1.
- **Fix**: `Expires` (IMF-fixdate) and `SameSite` (`Strict`, `Lax`, `None`) are written and read back. A name that is
  no token, and a value, `Path`, `Domain` or `Comment` that holds a `;` or a control character, are refused with an
  `IllegalArgumentException` that names the part, never the value; a space or a comma is still quoted. The same check
  applies to a `Cookie`. `CassiniRuntimeDelegateTest` serialised a comment `c;d` as `Comment="c;d"`: it now uses `c,d`.

## BUG-20261214-05 — A lone CR in the text of an SSE event started a field or an event of its own

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-sse-framing)
- **Severity**: medium (injection into the event stream of other subscribers; vidocq-security-scans#128, scan finding
  `20261203-F5`)
- **Symptom**: `CassiniSseEventSink.serializeEvent` split the comment and the serialized data of an event on LF only,
  while the SSE format ends a line on CR, LF or CRLF: a lone CR in text a client got into an event (a chat message, a
  notification) started an `id:`, `event:` or `retry:` field, or, with an empty line after it, a whole event in the
  client. The id and the name were written with no check, and `CassiniOutboundSseEventBuilder` accepted anything, so a
  line break there did the same. Every transport, the runtime included.
- **Minimal repro**: `SseFramingTest`.
- **Cause**: the serializer knew one line end of the three.
- **Fix**: the comment and the data are split on CRLF, CR and LF, each piece on a `:` or `data:` line of its own; an
  id or a name with a line break is refused with an `IllegalArgumentException` from `send`, before anything is
  written. A CRLF in data reaches the client as one line end, as before.

## BUG-20261214-06 — One SSE subscriber that read nothing stopped the broadcast to all

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-sse-broadcast-isolation)
- **Severity**: medium (denial of service of the event stream; vidocq-security-scans#138, scan finding `20261203-F15`)
- **Symptom**: `CassiniSseBroadcaster.broadcast` sent the event to each sink in turn, on the caller's thread. On Chappe
  a send waits, with no limit, for room in the client's queue of 64 chunks; on the JDK and servlet transports it
  blocks on the socket. A client that subscribed and kept its connection open without reading stopped the delivery to
  every subscriber registered after it, and held the thread that broadcast. Every transport, the runtime included.
- **Minimal repro**: `SseBroadcastIsolationTest`.
- **Cause**: one loop sent to every subscriber, and waited on each.
- **Fix**: each subscriber has a queue of its own, which a virtual thread sends in order while it holds events;
  `broadcast` queues the event and returns at once, with a stage that completes once every subscriber has taken it,
  failed or been dropped. A subscriber for which 1024 events already wait (`io.vidocq.cassini.sse.broadcastQueue`), or
  whose send has been blocked for 30 s (`io.vidocq.cassini.sse.broadcastTimeout`), is dropped: reported to the error
  listeners with an `IOException`, closed on a thread of its own, reported to the close listeners. A cascading
  `close` closes each sink once the events broadcast before are sent to it, and waits for that 30 s at most. A send
  whose stage fails is now reported to the error listeners too, as one that throws. `SseTest` waited for nothing after
  a broadcast: it now waits for the returned stages.

## BUG-20261214-19 — The temporary file of a File entity outlived its request

- **Date**: 2026-12-14
- **Id**: first logged as BUG-20261214-15 (commit `16901983b`), an id a Kerckhoffs entry merged first holds
- **Status**: FIXED (fix/cassini-file-entity-cleanup)
- **Severity**: medium (disk exhaustion; vidocq-security-scans#132, scan finding `20261203-F20`)
- **Symptom**: `MessageBodyRegistry.FileReader` copied a `java.io.File` request entity to a `cassini-upload-*.bin`
  temporary file and only registered it with `deleteOnExit`: the uploads of a running server added up in the
  temporary directory, up to the body limit of the transport per request (10 MiB on Chappe), and the list of files to
  delete at exit grew on the heap. A copy that failed left its partial file, neither deleted nor registered, so it
  outlived a restart. Every transport, the runtime included.
- **Minimal repro**: `FileEntityLifetimeTest`.
- **Cause**: nothing tied the file to the request that read it; `RequestCompletion.release`, which ends what a request
  uses, was not used.
- **Fix**: a file read for a request is deleted through `RequestCompletion.release` once the response is written, a
  `File` returned as the response included; one the application moved is left alone. A copy that fails deletes its
  partial file at once. A file the reader returns outside a request is still the caller's, deleted when the JVM exits.
  The size of a file is the size of the body, which `ResponsePipeline` reads whole before any reader: bounding the
  body on every transport is vidocq-security-scans#131.

## BUG-20261214-20 — Every Application served every CDI resource, whatever it listed

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-application-scoped-beans)
- **Severity**: medium (a resource reachable outside the URL space its constraint protects; vidocq-security-scans#126,
  scan finding `20261203-F19`)
- **Symptom**: `CassiniStackBuilderImpl.build` added every class `BeanProvider.getResourceClasses()` returned to the
  classes of the `Application`, even when its `getClasses()` or `getSingletons()` listed something, and
  `CassiniStack.builder()` picks a bean provider by itself whenever `cassini-cdi-vauban` or `cassini-cdi` is on the
  path. `CassiniServletInitializer` registers one servlet per `@ApplicationPath` class, so each of them also served the
  `@Path` beans of the others, outside the URL space a security constraint protected. Same for two `SeBootstrap`
  instances with a bean provider. Jakarta REST 4.0 §2.3.2 publishes only what an `Application` returns when either set
  is not empty.
- **Minimal repro**: `ApplicationBeanResourcesTest`.
- **Cause**: the merge of the bean provider's classes ignored what the `Application` listed.
- **Fix**: an `Application` that lists nothing gets every bean, as before. One that lists classes or singletons gets
  the `@Path` beans it lists and every `@Provider` bean: the platform's extensions register their filters so, the JWT
  and `@RolesAllowed` filters of Cervantes among them, and dropping them would remove security checks. A bean that is
  both a `@Provider` and a `@Path` resource the `Application` does not list is registered as a provider, and is no
  route.

## BUG-20261214-21 — A malformed Content-Type, Accept or request target gave a 500 and an ERROR stack trace

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-malformed-request-400)
- **Severity**: low (log flooding and an error rate at the will of any client; vidocq-security-scans#141, scan findings
  `20261203-F31` and `20261203-F32`)
- **Symptom**: `MediaTypes.parse` throws an `IllegalArgumentException` on a type that is no media type, and
  `Invoker.negotiate` and `RouteNegotiation.pickBestMatch` called it with no catch: `Content-Type: foo` or `Accept:
  foo` reached `DefaultCassiniHttpAdapter.dispatch`, which logged it at ERROR with its stack trace and answered `500`.
  Chappe accepts a request target holding `|`, `{` or a bad `%` escape and builds `Request.uri()` with `URI.create`,
  which throws once a query or matrix parameter, or `UriInfo`, asks for it: the same `500` and ERROR log. Every
  transport, the runtime included.
- **Minimal repro**: `MalformedRequestTest`.
- **Cause**: a failure to read the request was taken for a failure of the server.
- **Fix**: `negotiate` answers a header that is no media type with a `BadRequestException`, which the exception
  mappers see, and `pickBestMatch` falls back to the first candidate for it. When the invocation fails and the
  request target is no URI, the dispatch answers a `BadRequestException` too; the target is parsed only then, so a
  request that reads no URI still builds none (`RequestPathCopiesTest`). A failure of the application itself, an
  unparsable URI of its own included, is still a `500` logged at ERROR.

## BUG-20261214-22 — Two threads sending to one SSE sink mixed their events

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-sse-send-lock)
- **Severity**: low (a corrupted event stream; vidocq-security-scans#140, scan finding `20261203-F35`)
- **Symptom**: neither `CassiniSseEventSink.send` nor the streaming sinks of `cassini-jdk-http` and `cassini-servlet`
  took a lock: two threads sending to one sink, an application thread and a broadcaster say, interleaved their bytes
  in the JDK's chunked stream or the servlet output stream, and the chunk framing with them, so the client dropped
  the stream. Chappe hands each chunk to its queue in one piece and was not affected.
- **Minimal repro**: `SseConcurrentSendTest`.
- **Cause**: the write and the flush of an event were taken for atomic.
- **Fix**: `CassiniSseEventSink` holds a lock around the write and the flush of one event, and around the flush of a
  commit; the next send waits until the event is on the transport. `close` takes no lock: closing the stream is what
  ends a write blocked on a client that reads nothing.

## BUG-20261214-24 — A request body had no size limit on the JDK and servlet transports

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-entity-size-limit)
- **Severity**: medium (heap exhaustion by one request; vidocq-security-scans#131, scan finding `20261203-F7`)
- **Symptom**: `ResponsePipeline.readWhole` read every request entity whole, `InputStream` parameters included, with
  no bound, and so did the form readers of `FieldInjector` and `ParamExtractor`; `cassini-jdk-http` and
  `cassini-servlet` hand the raw stream over, and the container's `maxPostSize` applies to `getParameter` only. One
  request of a few gigabytes exhausted the heap. `reference.adoc` said the body was bounded by the transport, which only
  Chappe does (`maxRequestSize`, 10 MiB by default).
- **Minimal repro**: `RequestEntityLimitTest`.
- **Cause**: Cassini relied on the transport to bound the body.
- **Fix**: one helper, `RequestBodies.readWhole`, reads every body. On a transport that does not bound it by itself it
  reads at most `io.vidocq.cassini.maxEntitySize` bytes (10 MiB by default): a `Content-Length` over the bound is a
  `413` before anything is read, a longer body a `413` at the first byte past it. `CassiniHttpExchange` gains
  `boundsRequestBody()`, false by default, true for Chappe; a stream a request filter set is bounded whatever the
  transport.

## BUG-20261214-23 — A quote in a Link parameter added parameters or link-values

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-link-param-quoting)
- **Severity**: low (header injection limited to `Link`; vidocq-security-scans#130, scan finding `20261203-F33`)
- **Symptom**: `CassiniRuntimeDelegate.LinkDelegate.toString` and `StubLink.toString` wrote each parameter as
  `name="value"` without escaping `"` or `\` and without checking the name: a `"` in a title an application took from
  a client ended the quoted string, and the rest added parameters, a `rel` say, or whole link-values that the
  receiving client may follow. The readers split on `;` whatever the quotes, so a quoted `;` was cut too. Chappe
  refuses CR and LF in a header.
- **Minimal repro**: `LinkHeaderTest`.
- **Cause**: the writers quoted without escaping, and the readers did not know quoted-strings.
- **Fix**: one helper writes the parameters of both: each name a token, each value a quoted-string with `\` and `"`
  escaped; a name that is no token or a value with a control character other than a tab is refused with an
  `IllegalArgumentException` that names the parameter, never the value. One reader, shared by `LinkDelegate` and
  `Link.Builder.link(String)`, reads a value as a token or a quoted-string and undoes its escapes.

## BUG-20261214-25 — An SSE sink of a transport that cannot stream held every event and waited forever

- **Date**: 2026-12-14
- **Status**: FIXED (fix/cassini-sse-buffered-bounds)
- **Severity**: low (memory and a parked request per client; vidocq-security-scans#139, scan finding `20261203-F25`)
- **Symptom**: when the transport gave no streaming sink, `CassiniSseEventSink.send` appended to an unbounded buffer
  and never failed, so a broadcaster never dropped the sink, and the request waited in `awaitClose` with no bound for
  the application to close it; no client disconnect closed it. `cassini-servlet` fell back to it when the container's
  `flushBuffer` threw, the client gone most likely. Chappe, Foy and the JDK transport always stream.
- **Minimal repro**: `SseBufferedModeTest`, `ServletHttpExchangeTest.aStreamThatCannotStartIsClosed`.
- **Cause**: the buffered mode had no bound and no way out but the application.
- **Fix**: `ServletHttpExchange.openForStreaming` gives a closed sink when the headers cannot be sent, so a send fails
  and a broadcaster drops it. The buffered mode holds at most `io.vidocq.cassini.sse.maxBufferedSize` bytes (1 MiB by
  default): a send past it fails with an `IOException` and closes the sink, whose events are then sent. The `Invoker`
  closes a buffered sink when the transport says the client went away.

## BUG-20261215-01 — The JAX-RS client read a response body with no bound and no timeout

- **Date**: 2026-12-15
- **Status**: FIXED (fix/cassini-client-response-bounds)
- **Severity**: medium (heap exhaustion or a call held forever by a hostile upstream; vidocq-security-scans#136, scan
  finding `20261203-F11`)
- **Symptom**: `CassiniInvocationBuilder.sendHttp` read every response with `BodyHandlers.ofByteArray()`, the sync,
  async and rx invokers alike, with no bound on its size; timeouts default to none, and a `readTimeout` became
  `HttpRequest.timeout`, which stops once the headers arrive. A server that sent a body of a few gigabytes exhausted
  the caller's heap; one that sent its headers and then fell silent held the call forever. No runtime extension uses
  `cassini-client`, but the migration guides tell applications to declare it as their JAX-RS client.
- **Minimal repro**: `ResponseBoundsTest`.
- **Cause**: the body was read with the JDK's unbounded handler, and the read timeout covered the headers only.
- **Fix**: `BoundedBody` reads the body: at most `io.vidocq.cassini.client.maxEntitySize` bytes (client property,
  else system property, 10 MiB by default), and, when a `readTimeout` is set, a silence of at most that long between
  two pieces; past either, the subscription is cancelled and the call fails with a `ProcessingException`, caused by
  an `IOException` or an `HttpTimeoutException`. A body that keeps coming is read however long it takes. The body is
  still buffered whole before `readEntity`: reading it as a stream is left for later.

## BUG-20261215-03 — A DynamicFeature that threw left its resource method open for good

- **Date**: 2026-12-15
- **Status**: FIXED (fix/cassini-dynamic-feature-fail-closed)
- **Severity**: medium (a security check silently missing; vidocq-security-scans#106 and #172)
- **Symptom**: `FilterRegistry.configure` caught the `RuntimeException` a `DynamicFeature` threw and still marked the
  method configured, keeping whatever the features before it had registered. A method whose security feature threw
  (a `@RolesAllowed` feature, say) was served with no check for the life of the application, and a method first met
  at run time, through a locator that returns `Object`, was never configured again. `CassiniDynamicFeatureContext`
  also left out, silently, a filter class it could not make. Cervantes catches its own failures since
  BUG-20261210-135; any other feature was exposed.
- **Minimal repro**: `DynamicFeatureFailureTest`.
- **Cause**: the configuration failed open.
- **Fix**: the context collects what a feature registers, and the registry binds it to the method only once every
  feature ran without failing. A feature that throws, or registers a class that cannot be made with a public
  constructor without arguments, fails the configuration with an `IllegalStateException` naming it and the method:
  at startup the stack does not build; for a method first met at a request the request fails with a 500, and the next
  one runs the features again.

## BUG-20261218-01 — `UriInfo.getPath()` gave the path of the request URI, not the one the request was routed on

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-uriinfo-routed-path)
- **Severity**: low (a filter that decides on the path can disagree with the router; vidocq-security-scans#112)
- **Symptom**: a transport may route a request on another path than the one of its URI: Chappe routes `OPTIONS *`
  on `*` while its URI has an empty path, and a Chappe mount that strips its prefix hands `/api/files/x/` as
  `/files/x`. `UriInfo.getPath()` and `getPathSegments()` read the path of the request URI instead: the resource saw
  `files/x/`, and the filters' `UriInfo` subtracted the decoded base path from the decoded URI path, so that
  `getPath(false)` was decoded too (`a%2Fb` became `a/b`) and the context path alone gave `/api` instead of an empty
  path. Worse, once a pre-matching filter was registered, the dispatcher routed every request on the path of its
  URI, even when no filter set one: with any pre-matching filter, `OPTIONS *` reached the `@OPTIONS` method of the
  root resource (200), where without one it got a 404.
- **Minimal repro**: `RoutedPathTest`; `UriInfoTest.thePathIsTheOneTheRequestIsRoutedOn`.
- **Cause**: the routing path (`CassiniHttpExchange.routingPath()`) and `UriInfo` were computed apart, from
  different sources; the dispatcher recomputed the routing path from the URI after the pre-matching filters whatever
  they did.
- **Fix**: `UriInfo.getPath(boolean)` and `getPathSegments(boolean)` read the routing path of the exchange, which is
  the one a pre-matching filter's request URI gives once a filter set one; the filters' `UriInfo` gives the same, and
  honours `decode`. The dispatcher routes on the transport's routing path unless a pre-matching filter set the
  request URI. Under a Chappe mount that strips its prefix, `getPath()` no longer ends with the `/` the router does not
  see.

## BUG-20261218-02 — Providers an `Application` lists without `@Provider`, and every `Feature`, were left out

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-application-providers)
- **Severity**: medium (a security filter silently missing; vidocq-security-scans#101)
- **Symptom**: `CassiniStackBuilderImpl` registered as a provider only a class annotated with `@Provider`. A filter, or
  any other provider, that an `Application` lists in `getClasses()` or `getSingletons()` without the annotation, which
  only marks a class for discovery (Jakarta REST 4.0 §2.1, §4.1), never ran, and the server never configured a
  `jakarta.ws.rs.core.Feature`: an authentication filter registered either way left its resources open, with no
  message. A `@Provider` class that could not be made (no bean, no public constructor without arguments) was left out
  silently too.
- **Minimal repro**: `ApplicationProvidersTest`.
- **Cause**: only `DynamicFeature` was handled on the server; the client alone configured a `Feature`. The official TCK
  did not see it: its Arquillian container assembled the stack itself (`CassiniTestHarness`), registered the
  unannotated providers of the `Application` and configured its features in test code, and never went through
  `CassiniStackBuilderImpl`. It deploys through `CassiniStack.builder()` since branch `cassini-tck-real-builder`,
  which surfaced BUG-20261218-04 and BUG-20261218-05.
- **Fix**: a class or a singleton the `Application` lists that implements a provider interface is a provider. A
  `Feature` the `Application` lists, a `@Provider` bean, a provider given to the builder, or one another feature
  registers, is configured once per class when the stack is built (`StackFeatures`), against a server
  `FeatureContext` that sees the properties of the `Application`; the providers it registers are registered as the
  others, a class registered already left out. A resource, or a class of no provider interface, a feature registers is
  left out with a WARNING. A feature that throws, and a provider that cannot be made, stop the build with an
  `IllegalStateException` that names it. On Chappe, the Vidocq runtime does not hand the `Application` to the stack
  yet: a follow-up pull request does.

## BUG-20261218-04 — The builder made resources and providers with their constructor without arguments alone

- **Date**: 2026-12-18
- **Status**: FIXED (cassini-tck-real-builder)
- **Severity**: medium (a provider of `@Context` constructors stops the start; a resource runs with the wrong
  constructor)
- **Symptom**: `CassiniStackBuilderImpl` made a root resource and a provider with their constructor without arguments
  only. A resource with a wider public constructor (`@QueryParam`, `@HeaderParam`, `@Context`, ...) ran with the one
  without arguments, its fields left empty; a resource without one answered 500. A provider whose public constructors
  all take `@Context` parameters (Jakarta REST 4.0 §4.1.3) stopped the build: `The provider ... cannot be made`.
- **Minimal repro**: `ConstructorInjectionTest`; in the official TCK, `spec.resourceconstructor.JAXRSClientIT` (6
  errors) and `spec.provider.visibility.JAXRSClientIT` (the deployment fails), once the Arquillian container deploys
  through `CassiniStack.builder()`.
- **Cause**: the constructor selection of §3.1.2 and §4.1.3 lived in the TCK's test code (`CassiniTestHarness` and the
  `ContextProxies` of the Arquillian container), never in the builder, so the TCK stayed green.
- **Fix**: `InjectedConstructors`: of the public constructors whose every parameter the stack can supply, the one with
  the most parameters, a tie broken by signature with a WARNING. A root resource constructor takes `@Context`,
  `@HeaderParam`, `@CookieParam`, `@MatrixParam`, `@QueryParam` and `@PathParam` parameters, resolved for the request
  that makes the resource (chosen once per class); the constructor without arguments still goes through the generated
  adapter. A provider constructor takes `@Context` parameters: the deployment's `Application`, `Providers` and
  `Configuration`, and, for `HttpHeaders`, `UriInfo`, `Request`, `SecurityContext`, `ResourceInfo` and
  `ResourceContext`, the shared values of `ProviderContexts`, which resolve the request being processed when a provider
  method uses them. A bean provider or a resource factory still decides when it makes the instance.

## BUG-20261218-05 — The `Feature` and `DynamicFeature` service providers of an application were not loaded

- **Date**: 2026-12-18
- **Status**: FIXED (cassini-tck-real-builder)
- **Severity**: medium (a feature an application registers through `META-INF/services` never runs; a security filter
  registered that way would leave its resources open)
- **Symptom**: a `Feature` or a `DynamicFeature` an application lists in `META-INF/services` (Jakarta REST 4.0 §4.1.2)
  was neither configured nor applied on the server: its filters never ran.
- **Minimal repro**: `FeatureServicesTest`; in the official TCK, `jaxrs31.spec.extensions.JAXRSClientIT`
  (`featureIsRegisteredTest`, `dynamicFeatureIsRegisteredTest`) once the Arquillian container deploys through
  `CassiniStack.builder()`.
- **Cause**: the server loaded no service provider; the TCK's Arquillian container read the service files of the
  archive and configured them in test code.
- **Fix**: `FeatureServices`: when the stack is built, the `Feature` and `DynamicFeature` providers `ServiceLoader`
  finds through the context class loader, then through the class loader of the API, are registered, one per class,
  unless the `Application` sets `jakarta.ws.rs.loadServices` to `false`. A provider constrained to the client is left
  out, unmade; one that cannot be loaded stops the build. `cassini-core` declares `uses` for both services. Humboldt's
  `HumboldtClientTracingFeature`, a `Feature` service that registers client filters only, is now
  `@ConstrainedTo(RuntimeType.CLIENT)`, so that a server leaves it out instead of warning about its filters at each
  start; the Cassini client still loads it.

## BUG-20261218-06 — A query string had no bound on its parameters

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-query-parameter-limit)
- **Severity**: medium (memory amplification before any authentication; vidocq-security-scans#116)
- **Symptom**: every reader of a query string split it whole on `&`, with no count: `UriInfo.getQueryParameters()`
  (`CassiniHttpExchange.queryParams`, `CassiniUriInfo`), the `@QueryParam` parameters and fields (`FormDecoder.parse`),
  and the filters' `UriInfo`. Each distinct name kept a string, a map entry and a list, many times its size, on any
  resource, and a pre-matching filter that read the query did so before any check. The request target bounds the
  query (Chappe's request line, the JDK server's headers, the servlet container), but a target of tens of kilobytes
  still makes tens of thousands of parameters. The form body has had its own bound since BUG-20261214-01.
- **Minimal repro**: `QueryParameterLimitTest`: a `GET` with 1001 parameters was served (`200`, or `404` for no
  resource) instead of refused, after a pre-matching filter had read them all.
- **Cause**: the query string was left out of the form bound on the ground that the request target bounds it.
- **Fix**: `DefaultCassiniHttpAdapter` counts the parameters on the raw target (`FormDecoder.checkQueryParameters`,
  each non-empty pair, repeated names included, without splitting it) before the pre-matching filters: past 1000,
  the bound of Tomcat's `maxParameterCount` and of Foy's request parameters, the request is answered `414` through a
  `WebApplicationException`. The system property `io.vidocq.cassini.query.maxParameters` changes the bound. A query a
  pre-matching filter sets with `setRequestUri` is the application's and is not counted.

## BUG-20261218-07 — Many short header lines in multipart parts kept many times the body on the heap

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-multipart-header-lines)
- **Severity**: medium (memory amplification where a multipart body is read; vidocq-security-scans#98)
- **Symptom**: the `multipart/form-data` reader bounded the parts of a body (1000) and the bytes of the header section of
  a part (8192), not its lines. A body of 1000 named parts, each with 8 KiB of distinct short header lines (`h1:`,
  `h2:`, ...: 8.2 MB), kept 216 MiB on the heap for the whole request, a string, a list and a map entry per line.
- **Minimal repro**: `MultipartFormDataProviderTest.manyShortHeaderLinesAreContentTooLarge`: a part of 17 header lines
  was read.
- **Cause**: BUG-20261204-14 bounded the bytes of a header section, which still allows about 2000 four-byte lines per
  part.
- **Fix**: a part holds at most 16 header lines, a line without a colon included (RFC 7578 gives a part a
  `Content-Disposition`, a `Content-Type` and, deprecated, a `Content-Transfer-Encoding`); one more is a 413, counted
  before the line is kept. The system property `io.vidocq.cassini.multipart.maxPartHeaders` changes the bound. With the
  other bounds a body keeps at most 16,000 header lines.

## BUG-20261218-08 — The multipart parser and writer disagreed with RFC 2046 on delimiters, parameters and escaping

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-multipart-rfc2046)
- **Severity**: medium (a filtering proxy and Cassini see different fields; vidocq-security-scans#99)
- **Symptom**: the `multipart/form-data` reader took `--boundary` as a delimiter anywhere, in the middle of a line and
  whatever followed it, so the content of one field could open a second field where a conforming parser sees one. It
  found `name=` inside a quoted file name: `filename="x; name=evil"; name="real"` named the part `evil"`. The writer
  copied `"`, CR and LF into a name or a file name and accepted a boundary the reader refuses.
- **Minimal repro**: `MultipartFormDataProviderTest`: `aDelimiterInTheMiddleOfALineIsContent`,
  `aDelimiterFollowedByOtherCharactersIsContent`, `aQuotedFileNameHidesNoName`, `aQuotedPairIsUnescaped`,
  `aNameAndAFileNameWithQuotesAndBackslashesReadBackIdentically`,
  `theWriterRefusesALineBreakInANameAFileNameOrAHeader`, `theWriterRefusesABoundaryTheReaderRefuses`.
- **Cause**: the delimiter search looked for `--boundary` alone; parameters were found by substring.
- **Fix**: a delimiter is CRLF and `--boundary` (only the first may open the body), followed by transport padding
  and a CRLF, or by `--`; any other occurrence is content, and the CRLF before a delimiter belongs to it. The
  parameters of a `Content-Disposition` are split as tokens and quoted-strings, quoted pairs unescaped, the first of a
  name winning. The writer escapes `"` and `\` as quoted pairs, refuses a header line with a CR or a LF and a
  boundary RFC 2046 does not allow, with an `IllegalArgumentException`.

## BUG-20261218-09 — A filter a DynamicFeature registered ran for every resource class inheriting the method

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-dynamic-binding-and-type-variables)
- **Severity**: low (filters run where they were not registered; vidocq-security-scans#181)
- **Symptom**: the features run once per resource class and method, but `FilterRegistry.registerDynamic` bound what
  they registered to the Java method alone. Two resource classes inheriting the same method each ran the filters and
  interceptors registered for the other: a role check a feature read on one class also applied to the other (stricter
  for Cervantes's class roles, but any filter that changes the request applied where it was not meant to).
- **Minimal repro**: `DynamicBindingPerClassTest`: `First` and `Second` inherit `Base.get()`; each got the response
  filter and the writer interceptor registered for both (`[Second, First]`).
- **Cause**: `FilterEntry.dynamicTarget` held the `Method`, not the resource class.
- **Fix**: a dynamic entry holds its resource class too (`FilterEntry.dynamicFor(instance, resourceClass, method)`),
  and binds a route only for that class, the classes a sub-resource locator declares included.

## BUG-20261218-10 — A parameter typed by a type variable made its routes answer 404 or 415

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-dynamic-binding-and-type-variables)
- **Severity**: low (a valid resource is not served; vidocq-security-scans#181)
- **Symptom**: a resource method inherited from a generic class (`GenBase<T>`, `StringResource extends
  GenBase<String>`) whose parameter is typed `T` was read with the erased type `Object`: a `@PathParam` or
  `@QueryParam` could not be converted, so every route answered `404`, and no reader took the entity, a `415`.
- **Minimal repro**: `TypeVariableParameterTest` (path, query and entity parameters, for `String` and `Integer`).
- **Cause**: `MethodParameters` read the types of a method once, by its declaring class, whatever resource class
  inherited it.
- **Fix**: `MethodParameters.of(method, resourceClass)` resolves the type variables of the parameters and of the
  return type against the resource class (its generic superclasses and interfaces, through variables bound to other
  variables), and caches them by resource class; a method without a type variable stays shared. The argument
  resolution, the entity read and the response pipeline ask it with the route's resource class.

## BUG-20261218-11 — Some exception messages quoted whole request values

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-message-excerpts)
- **Severity**: low (log forging and oversized log lines where an application logs the message; vidocq-security-scans#47)
- **Symptom**: most messages quote what the client sent through `RequestText.excerpt` (one line, 200 characters),
  but `MediaTypes` quoted a whole invalid media type, `FieldInjector` and `ParamExtractor` the whole read error of a
  form body, the router's `NotFoundException` the whole method and path, and `CassiniRuntimeDelegate` a whole
  malformed `Link`, line breaks included, into the message an `ExceptionMapper` or a log line gets.
- **Minimal repro**: `MessageExcerptTest` (10,000 characters with a CR LF in each case).
- **Cause**: these messages were written before the excerpt rule (BUG-20261204-01) and were not revisited.
- **Fix**: each goes through `RequestText.excerpt`. The exception a parameter conversion threw stays the cause of the
  `WebApplicationException`, as Jakarta REST §3.2 requires (an `ExceptionMapper` reads it); Cassini logs a cause only
  with an unmapped `500`, so no Cassini log line quotes it.

## BUG-20261218-13 — Generated adapters inlined String conversions that declare checked exceptions

- **Date**: 2026-12-18
- **Status**: FIXED (fix/cassini-checked-param-constructors)
- **Severity**: low (an application does not compile, or a refused value answers 500; vidocq-security-scans#46)
- **Symptom**: for a `@*Param` field whose type converts through a `valueOf`, `fromString` or `(String)` constructor
  that declares a checked exception (`java.net.URI`, whose constructor throws `URISyntaxException`), the processor
  inlined the call in a `try` that catches runtime exceptions only: the generated source did not compile. The
  run-time generator emitted the same call in bytecode, where nothing checks it, so a refused value escaped the `404`
  of a query parameter as a checked exception.
- **Minimal repro**: `CassiniResourceProcessorTest.aParamTypeWhoseConversionDeclaresACheckedExceptionCompiles`
  (unreported `URISyntaxException`, `IOException`, `Exception`); `RuntimeAdapterGeneratorTest
  .aConversionThatDeclaresACheckedExceptionIsNotInlined` (`STRING_CTOR` chosen for `URI`).
- **Cause**: the inline strategy looked at the member's presence and visibility, not at the exceptions it declares;
  `InjectionSupport.coercionError` takes a `RuntimeException`.
- **Fix**: both generators fall back to `support.param` (`ParamValueConverter`, which maps a refused value to the
  `404` or `400` of its parameter) when the member they would inline declares a checked exception. The SPI is
  unchanged.

## BUG-20261220-01 — The run-time generator emitted invalid bytecode for a list of an enum or of a String-constructor type

- **Date**: 2026-12-20
- **Status**: FIXED (fix/cassini-list-param-verifyerror)
- **Severity**: medium (every request to a resource, or a bean parameter, that has such a field failed)
- **Symptom**: a resource with a field `@QueryParam("c") List<Color> colors` (or `Set<Color>`, `SortedSet<Color>`; the
  same for `@HeaderParam`, `@CookieParam`, `@MatrixParam`, `@FormParam`), where `Color` is a public enum without
  `fromString`, or a public type that only has a `(String)` constructor, got an adapter that failed verification:
  `java.lang.VerifyError: Bad local variable type ... Type top (current frame, locals[8]) is not assignable to
  integer`. A `VerifyError` is an `Error`: the adapter registry caught `Exception` only, so it escaped the lookup, and
  every request to that resource failed with it (the reflective fallback was never reached). Methods that take such a
  list as a parameter are converted by the invoker, not by the adapter, but sit in the same class, so they failed too.
- **Minimal repro**: `ListParameterConversionTest` (any of its fields, before the fix).
- **Cause**: the conversion of an element parked its String in local slot 8 (`Enum.valueOf`, `new E(String)`), the slot
  the collection loop holds the list size in as an `int`; the verifier merged both types at the loop head.
- **Fix**: the scalar conversion takes the scratch slot as a parameter: slot 8 for a scalar field, slot 12 (after the
  five slots the collection loop holds) for an element. The registry now also treats a `LinkageError` of a
  pre-generated or generated adapter like any other failure: one warning naming the resource, then the reflective path
  (`BrokenAdapterFallbackTest`).
- **Open**: an unknown enum constant in a `SortedSet<Enum>` field is a `null` element (as in a list, as for a scalar
  field), which the `TreeSet` refuses: the request answers 500, where the same parameter of a method answers 404.
  Tracked and fixed as BUG-20261220-02.

## BUG-20261220-02 — An unknown enum constant was a null value, and a 500 in a SortedSet field

- **Date**: 2026-12-20
- **Status**: FIXED (fix/cassini-unknown-enum-constant)
- **Severity**: medium (a request naming a constant the enum does not have was served with a null value, or answered 500)
- **Symptom**: a `@QueryParam("c")` of a plain enum (no `fromString`), as a field, a method parameter or an element of
  a `List`, `Set` or `SortedSet`, took `null` for `?c=PURPLE`. In a `SortedSet` field the `TreeSet` refused the null
  element: the request answered 500. A value a `(String)` constructor refuses was a 404 meanwhile. Found with
  BUG-20261220-01, left open there.
- **Minimal repro**: `ListParameterConversionTest.anUnknownConstantInACollectionOfAnEnumFieldIsA404` (`/enum/field?fo=RED&fo=PURPLE`
  answered 500), `anUnknownConstantInAListOfAnEnumParameterIsA404` and `anUnknownConstantInAHeaderIsA400` (200).
- **Cause**: the three converters caught the `IllegalArgumentException` of `Enum.valueOf` and gave `null`: the
  reflective `ParamValueConverter`, the run-time `RuntimeAdapterGenerator` and the code `cassini-processor` writes.
  Jakarta REST 4.0 §3.2 makes a value the conversion refuses a failure: `NotFoundException` for `@QueryParam`,
  `@PathParam` and `@MatrixParam`, `BadRequestException` for the others.
- **Fix**: `Enum.valueOf` throws through the three converters, whose callers already map a conversion failure to 404
  or 400, as for any other type. Tests at each level: `ParamValueConverterTest`,
  `RuntimeAdapterGeneratorTest.m6b_enumPlainUnknownValueIsACoercionError`,
  `CassiniResourceProcessorTest.anUnknownConstantOfAPlainEnumIsACoercionError`, and end to end in
  `ListParameterConversionTest`.

## BUG-20261221-53 — A sub-resource locator and its root class ran for any caller; no security annotation covered them

- **Date**: 2026-12-21
- **Status**: FIXED (fix/cassini-locator-security)
- **Severity**: medium (CWE-862: a caller with no token reached a sub-resource of a protected root;
  vidocq-security-scans#344, F201)
- **Symptom**: Cassini creates the root resource and runs the sub-resource locators of a route before the post-matching
  filters, and the dynamic features bind their filters to the final resource method alone. A `@RolesAllowed("admin")`
  on a root class with a locator, leading to a sub-resource whose `@GET` method carries no annotation, was enforced by
  nothing: a request with no token ran the root, the locator and the method, and got `200`.
- **Minimal repro**: `LocatorGuardTest` (no guard was asked; a refusal expected as `403` gave `200`);
  `CervantesJwtIntegrationTest.aLocatorOfAProtectedRootIsCheckedBeforeItRuns` (`GET /located/sub` with no token).
- **Cause**: no code read the security annotations of a root class or of a locator; only the final method went through
  the filters Cervantes's `RolesAllowedDynamicFeature` binds.
- **Fix** (maintainer decision: check at the locator, as interceptor-based servers do): a new Cassini SPI,
  `io.vidocq.cassini.spi.security.LocatorGuard`, found by `ServiceLoader` when the stack is built, is asked before each
  locator runs: the first with the root class, before the root is created; each next one with the class of the object
  it runs on, on the typed and the `Object` paths. Cervantes provides `CervantesLocatorGuard` (a service, no bean, so
  `cassini-api` stays a compile-time dependency), which applies `RolesAllowedDynamicFeature.effectiveConstraint` to the
  locator and answers as `RolesAllowedRequestFilter` does: `401` with the Bearer challenge, `403`. Calls that passed may
  now get `401` or `403`.

## BUG-20261222-50 — An IDE build of one resource dropped the other resources from the services files

- **Date**: 2026-12-22
- **Status**: FIXED (fix/processor-incremental-aggregates)
- **Severity**: medium (Eclipse and VS Code: the routes of every resource the edit did not touch answered `404`)
- **Symptom**: after a full build, an edit of one source in Eclipse (JDT's incremental build) rewrote
  `target-ide/classes/META-INF/services/io.vidocq.cassini.spi.gen.ResourceAdapter` and `…RouteProvider` with the
  resources of the recompiled sources only. An unchanged `HelloResource` lost its adapter and its routes.
- **Minimal repro**: `IncrementalServicesTest.aBuildOfOneResourceKeepsTheOthers` (compile two resources, then one of
  them again over the same output, with it on the class path: the services files listed one).
- **Cause**: `CassiniResourceProcessor` wrote the four services files at the last round from what this compilation
  generated. An IDE compiles the changed sources only, so the file lost the providers of the others.
- **Fix**: each services file is the providers of this compilation, then those the previous file listed that this
  compilation did not decide on, kept while the provider class and its resource class still resolve and the resource
  still carries the annotation that made it (`@Path` for routes, `@Provider`, `@ApplicationPath`). Maven deletes the
  file before a compilation (`createdFiles.lst`), so a full build writes the same file as before. A compilation with
  no `@Path`, `@Provider` or `@ApplicationPath` element does not call the processor (javac and JDT), so an entry of a
  removed resource stays until the next compilation that holds one; the registry then finds no class and skips it.

## BUG-20261226-62 — Concurrent first requests to a resource class could answer 500

- **Date**: 2026-12-26
- **Status**: FIXED (fix/cassini-adapter-publication)
- **Severity**: medium (transient, at the start of an application that does not export its resource package)
- **Symptom**: while the first request to a resource class was resolving its adapter, another request to that class
  could answer `500`, with an `IllegalAccessException` from `Invoker`.
- **Minimal repro**: `AdapterRegistryPublicationTest.anAdapterSeenDuringAnotherThreadsAdoptionHasItsMethodIds`.
- **Cause**: `AdapterRegistry.adopt` published the adapter in its cache before filling the method id map. A request
  in between got the adapter and the method id `-1`, so it took the reflective dispatch, which a closed package
  refuses.
- **Fix**: an adapter and its method ids are published together, in one cache entry.

## BUG-20270101-150 — A request could read the `@Context` values of another in an object a sub-resource locator returned

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-shared-request-context)
- **Severity**: medium (identity or data across users)
- **Symptom**: a sub-resource locator may return an object that concurrent requests share (a cached instance, `this`
  on a singleton resource). Each request wrote its own `HttpHeaders`, `SecurityContext`, `UriInfo` and `Request` into
  the `@Context` fields of that object, so a request that ran between the injection and the read got the values of
  another. A `@Context ContainerRequestContext` field of a provider or of a shared resource did the same. Objects of
  a typed locator chain got their fields before the post-matching filters ran, so a `SecurityContext` a filter set
  after the locators was not the one the field read.
- **Minimal repro**: `SharedLocatedObjectsTest`: a typed and a dynamic locator that return a cached sub-resource, a
  shared resource with a `ContainerRequestContext` field (each forces the interleaving: one request waits in the
  method while another runs), and a post-matching filter that sets the `SecurityContext` of a located object's field.
- **Cause**: the injection assumed an object made for the request. Only the root resource and the providers were
  given values that resolve the request being processed (BUG-20261208-03), and `ProviderContexts` had none for a
  `ContainerRequestContext`.
- **Fix**: `Invoker.injectLocatedFields` gives every object a locator returns, on the static and the dynamic path,
  the shared values of `ProviderContexts` (`Holder.RESOURCE`), which are right for an object of one request too and
  read the current exchange at each call, so a filter's `SecurityContext` counts. `ProviderContexts` has a
  `ContainerRequestContext` that resolves the current request for each read; a call that would change the request
  (`setMethod`, `setRequestUri`, `setEntityStream`, `setSecurityContext`, `abortWith`) throws
  `UnsupportedOperationException`, as the context it would change was built for that call and lost. A `@Context`
  value of a located object is now used only on the thread of the request: a thread an asynchronous method starts
  must read it before, as for a shared resource.
## BUG-20270101-151 — The annotations of a bean behind a client proxy that does not extend it were ignored on a located object

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-located-bean-class)
- **Severity**: medium (a class-level or method-level security annotation or name binding not applied)
- **Symptom**: a sub-resource locator returns the client proxy of a normal-scoped bean whose class has a final
  method: the proxy implements the bean's interfaces and extends nothing of the bean. `@RolesAllowed`, `@DenyAll`
  and name bindings on the bean class or on its methods registered no filter, and the bean's methods ran for any
  caller (BUG-20261205-100 and BUG-20261207-01 listed the case as not covered). The locator guards were also given
  the raw class of a container-generated subclass (`<Bean>$$Intercepted`), whose class-level annotation is not the
  bean's, so a locator the bean inherits was not checked against it.
- **Minimal repro**: `LocatedBeanClassTest` (a typed and an `Object` locator returning a proxy of each kind; a locator
  guard behind an intercepted subclass); `FinalMethodProviderTest.aProviderIsItsClientProxyAndStatesItsClass`.
- **Cause**: `ResourceMethod.classBehind` only walks superclasses, which never reach the bean class of such a proxy.
- **Fix**: `BeanProvider.beanClassOf(Class)`, a default method answering empty, names the bean class behind a
  generated class; `VaubanBeanProvider` answers with `ClientProxyClass.beanClassOf`. `ResourceMethod.onInstanceOf`
  adds that class and its superclasses, with their methods, to the classes whose annotations bind the route
  (`boundAlsoBy`), which the dynamic features and the name bindings read; the route keeps its resource class, since
  the request runs on the proxy. The locator guards get the bean class, else the class behind a generated subclass.
  Not changed: an object whose class a container generated and whose bean class no provider names keeps the route as
  it was, and is not refused (see the report to the maintainer).

## BUG-20270101-156 — The method that implements a route was not found behind a bridge method

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-bridge-implementation)
- **Severity**: medium (a security annotation or name binding on the implementing method not applied)
- **Symptom**: `ResourceMethod.implementationOf` looked for the method of the bean class with the erased parameter
  types of the route, and skipped bridge methods. The typed override of a method an interface declares with a type
  variable (`save(T)` implemented as `save(String)`) stands behind a bridge method of the erased signature: the
  implementing method was not found, so its `@RolesAllowed`-like annotation and its name bindings were ignored, and the
  dynamic features saw the interface method. (The public method that a non-public class declares, behind the bridge
  the compiler makes in its public subclass, was found already: the test stays.)
- **Minimal repro**: `BridgeImplementationBindingTest`.
- **Cause**: a bridge was never followed to the method it stands for.
- **Fix**: when only a bridge has the erased signature, `implementationOf` follows it to the method of the class whose
  parameter types narrow the bridge's (the only one, else the route keeps the interface method). The bridge itself is
  never the implementation.
## BUG-20270101-152 — A stream a reader interceptor or a client response filter set was read with no bound

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-replaced-stream-bound)
- **Severity**: medium (heap or temporary disk exhaustion by a small body that a decompressing stream expands)
- **Symptom**: the request body bound (`io.vidocq.cassini.maxEntitySize`) covers what the transport delivers and a
  stream a request filter sets, but a `ReaderInterceptor` that calls `setInputStream` (a decompressing one) handed the
  built-in readers a stream of any length, which they read whole. The client did the same with a stream a
  `ClientResponseFilter` sets: `readAllBytes()` with no bound, past `io.vidocq.cassini.client.maxEntitySize`.
- **Minimal repro**: `RequestEntityLimitTest.aStreamAReaderInterceptorSetIsBoundedWhateverTheTransport`,
  `ResponseBoundsTest.aStreamAResponseFilterSetPastTheBoundFailsTheCall`.
- **Cause**: the bound was applied where the body is read from the exchange, before the interceptors and the filters.
- **Fix**: `CassiniReaderInterceptorContext` wraps a stream that is not the one it was built with in a stream that
  fails with `413` at the first byte past the bound; `CassiniClientResponseContext` reads what a filter's stream holds
  up to the client bound, one byte more fails the call with a `ProcessingException`. A stream the interceptor only
  wraps stays readable up to the bound.
## BUG-20270101-153 — The fallback writer sent the text of any entity under the media type the client's Accept chose

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-fallback-writer-plain)
- **Severity**: medium (script in the application's origin, for a method with no `@Produces` that returns text a user
  stored)
- **Symptom**: for an entity no writer handles, the last-resort writer sends its `toString()`. A method with no
  `@Produces` takes the media type from the `Accept` header, which a browser sends as `text/html,...`: the text went
  out as `Content-Type: text/html`, and the browser ran any markup in it.
- **Minimal repro**: `FallbackWriterMediaTypeTest.theToStringOfAnEntityIsPlainTextWhateverTheClientAccepts`.
- **Cause**: `ResponsePipeline.producedMediaType` kept the media type chosen from `Accept` for every writer, the
  fallback one included.
- **Fix**: the response of the fallback writer is `text/plain` (a `text/plain` media type keeps its parameters) with
  `X-Content-Type-Options: nosniff`. A `String` entity keeps the media type the method negotiated (Jakarta REST §4.2.3).
## BUG-20270101-154 — A typed client call's error, let through a resource method, relayed the upstream response

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-client-error-relay)
- **Severity**: medium (error text, headers and cookies of another service served from this origin)
- **Symptom**: a typed client call (`request().get(Type.class)`) throws a `NotFoundException`, `ClientErrorException`,
  ... that holds the response of the service it called. A resource method that lets it through was answered with that
  response as it is: its status, its headers (`Set-Cookie`, `Location`) and its body, which the service chose.
- **Minimal repro**: `UpstreamResponseRelayTest.anUpstreamResponseIsAnsweredByItsStatusOnly`.
- **Cause**: `Invoker.renderWebAppException` answers the response of a `WebApplicationException` whatever built it.
- **Fix**: a response that another implementation built (the client's, not `CassiniResponse`) is answered by its
  status alone, and an `ExceptionMapper` of the exception is asked as for a response with no entity. The response
  Cassini built is sent as before. The exception keeps its response for the application that catches it.

## BUG-20270101-155 — A client's Accept or Content-Type could pick a less specific route than the URI template did

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-template-before-media-type)
- **Severity**: medium (a method reserved for other paths reached through the weights of an `Accept` header)
- **Symptom**: among the methods that match one path and verb, `RouteNegotiation` added the URI template terms and the
  media type terms into one score. The weight of an `Accept` entry is not bounded (`q=1e9`, `q=5`) and one point of
  `q` weighed as much as one literal character of the template, so a client could make the less specific method win,
  for instance `/things/{id}` over `/things/list`.
- **Minimal repro**: `RouteNegotiationTest.the_most_specific_template_wins_whatever_the_weights_of_accept`.
- **Cause**: Jakarta REST 4.0 §3.7.2 step 2 picks the template first and negotiates the media types only among the
  methods of that template; the score mixed both.
- **Fix**: `pickBestMatch` keeps the candidates of the most specific template (class literals, template literals,
  captures, fewer default captures) and only ranks those by `@Consumes` and `@Produces`; a request that fits none of
  them gets `415` or `406` with no other template to fall back on. `MediaTypes.quality` and the `qs` weight are
  clamped to 0..1, and NaN is read as 1 (RFC 9110 §12.4.2).
## BUG-20270101-157 — Application singletons of providers that share an annotated ancestor were collapsed to one

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-application-singletons)
- **Severity**: medium (a provider, a security filter among them, never registered)
- **Symptom**: `Application.getSingletons()` instances were kept by the class that carries `@Provider` or `@Path`, the
  first annotated ancestor. Two singletons of subclasses of one annotated provider shared that key, and the last replaced
  the others: a filter the application listed never ran.
- **Minimal repro**: `ApplicationSingletonProvidersTest.everySingletonOfAProviderIsRegistered`.
- **Cause**: `CassiniStackBuilderImpl.collectApplication` put each singleton under its annotated class.
- **Fix**: a provider singleton that another replaces under the same key is given back and registered for itself, as
  the providers given to the builder are; a replaced resource instance is logged as a warning, the last one being
  served as before.
## BUG-20270101-158 — A Feature a DynamicFeature registers was dropped and its method marked configured

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-dynamic-feature-components)
- **Severity**: medium (the checks a feature was to install missing from the method)
- **Symptom**: a component that a `DynamicFeature` registers and that is neither a filter nor an interceptor (a
  `Feature`, for one) was dropped with no error and no warning, and the resource method was marked configured: it was
  served without the checks that component was to bring.
- **Minimal repro**: `DynamicFeatureComponentsTest`.
- **Cause**: `FilterRegistry.registerDynamic` binds filters and interceptors and ignores anything else.
- **Fix**: a `Feature` is configured for the method, and what it registers is bound to it; its failure fails the
  configuration as any other feature failure does. A component of any other kind is logged as a warning naming it and
  the method, not dropped in silence.
## BUG-20270101-159 — The class of the instance that serves a root resource was not read for its annotations

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-root-instance-class)
- **Severity**: medium (a security annotation or name binding on a subclass instance ignored)
- **Symptom**: an `Application.getSingletons()` instance of a subclass, served under the `@Path` of its superclass,
  was routed by the superclass's routes alone: a security annotation on a method the subclass overrides, and its name
  bindings, were ignored. The same holds for an instance of another class for the same path.
- **Minimal repro**: `RootInstanceClassBindingTest`.
- **Cause**: routes were scanned on the class that carries `@Path`, and the instance's class was consulted for located
  objects only (BUG-20261205-100).
- **Fix**: when the stack is built, the routes of a resource class whose singleton is of a subclass are read on that
  subclass (`ResourceMethod.onInstanceOf`), the dynamic features run on them, and the instance is served under its own
  class too. An instance that a bean provider or a resource factory hands out at run time is not covered.
## BUG-20270101-160 — An SSE sink outlived service() of the servlet without an asynchronous cycle

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-servlet-sse-async)
- **Severity**: medium (later writes could reach the response of another request)
- **Symptom**: `cassini-servlet` returned from `service()` once the dispatch ended, while a broadcaster or an
  application thread kept writing to the sink of a Server-Sent Events response. A container recycles the request and
  the response of a call that started no asynchronous cycle, so a later write went to an object that may serve another
  client.
- **Minimal repro**: `ServletHttpExchangeTest.aStreamKeepsTheRequestOpenUntilTheSinkIsClosed`.
- **Cause**: `ServletHttpExchange.openForStreaming` never called `startAsync()`.
- **Fix**: the request goes asynchronous (no timeout of its own) when the stream opens and completes when the sink
  closes or a write fails; a container without asynchronous support holds the `service()` call until the sink is over.
## BUG-20270101-161 — ResponseBuilder.clone() shared its header lists with the original

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-builder-clone)
- **Severity**: low (one response changing the headers of another)
- **Symptom**: `clone()` copied the header map entry by entry but not the lists: a value added to a name the original
  already had was added to both builders. `replaceAll` kept the lists of the map it was given.
- **Minimal repro**: `CassiniResponseTest.a_cloned_builder_does_not_share_the_values_of_a_header_it_already_has`,
  `replaceAll_keeps_the_lists_of_the_map_it_was_given_apart_from_the_builder`.
- **Cause**: `MultivaluedMap.putAll` shares the value lists.
- **Fix**: both copy the lists (`MultivaluedHashMap` copy constructor), as `build()` does.
## BUG-20270101-162 — Client: cookie(name, value) was written to the Cookie header unchecked

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-client-cookie)
- **Severity**: low (a header line or another cookie added by a value)
- **Symptom**: `Invocation.Builder.cookie(String, String)` wrote `name=value` as it was: a value with a CR, LF or `;` added
  a header or cookies, while `cookie(Cookie)` checked both.
- **Minimal repro**: `InvocationBuilderHeadersTest.a_cookie_that_would_add_another_header_or_cookie_is_refused`.
- **Cause**: the two overloads did not share their check.
- **Fix**: `cookie(String, String)` builds a `Cookie` and goes through `cookie(Cookie)`: a name that is a token and a
  value with no `;` and no control character, an `IllegalArgumentException` otherwise, before any request.
## BUG-20270101-163 — Link.Builder.build(values) did not percent-encode template values

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-link-builder-encoding)
- **Severity**: low (a value changing the structure of a link URI)
- **Symptom**: a value that fills a template of a link's URI went into the URI as it was: `build("a/b?c#d")` added a
  path segment, a query and a fragment.
- **Minimal repro**: `CassiniRuntimeDelegateTest.linkBuilder_encodesTheValuesOfTheTemplates`.
- **Cause**: `StubLinkBuilder.substituteTemplates` appended `String.valueOf(value)`.
- **Fix**: each value is percent-encoded as data (every byte but an unreserved one), a `%` of it included, as
  `UriBuilder.build(Object...)` does.
## BUG-20270101-164 — UriBuilder.host() and userInfo() accepted characters that end the authority

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-uri-builder-authority)
- **Severity**: low (a host or a user info turning into a path, a query or another host)
- **Symptom**: `host("a.example/evil?x=1")` was accepted, its validation only asking `java.net.URI` to parse the result,
  and the authority was written raw: the rest became a path and a query. A user info with `@` or `/` ended the user info
  the same way.
- **Minimal repro**: `CassiniUriBuilderTest.host_rejects_the_characters_that_end_the_authority`,
  `userInfo_is_encoded_for_its_component`.
- **Cause**: no check of the characters of the host, no encoding of the user info.
- **Fix**: `host` refuses `/ ? # @ \`, spaces and control characters with an `IllegalArgumentException`;
  `userInfo` percent-encodes what the user info component does not allow, an existing `%XX` and a template kept.
## BUG-20270101-165 — JDK transport: a request target that starts with two slashes lost its first segment

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-jdk-request-target)
- **Severity**: low (a path that a component in front did not see reaching a resource)
- **Symptom**: `GET //admin/users` reached `java.net.URI` as a network-path reference: `admin` became an authority and
  the path Cassini routed was `/users`.
- **Minimal repro**: `JdkHttpRequestTargetTest.aTargetWithTwoLeadingSlashesIsRefused`.
- **Cause**: the adapter trusted the path of the parsed URI.
- **Fix**: the adapter refuses with `400` a target that has an authority and no scheme.
## BUG-20270101-166 — The Content-Type writer dropped the quotes of media type parameters

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-media-type-quoting)
- **Severity**: medium (a parameter value that adds a media type or changes the structure of a header)
- **Symptom**: `MediaTypes.format` wrote `;name=value` as it was: a value with a comma, a semicolon, a quote or a
  control character was written raw, so that `text/plain;a="x,text/html"` reached the wire as `text/plain;a=x,text/html`,
  which a peer reads as two media types. `parse` cut quoted values at a `;` or a `,`, and accepted an unquoted value with a
  comma or a space.
- **Minimal repro**: `MediaTypesTest` (the quoting, the escaping, the refusals and the quoted separators).
- **Cause**: format and parse did not follow RFC 9110 §5.6.6 (a parameter value is a token or a quoted-string).
- **Fix**: `format` writes a value as a token, else as a quoted-string with `\` and `"` escaped, refuses a control
  character, a parameter name or a type that is no token; `parse` splits on `;` and `,` outside quoted-strings, resolves
  the escapes of a quoted value and refuses an unquoted value with a comma, a space, a quote or a control character.
## BUG-20270101-167 — Percent-encoded unreserved characters were not decoded before the route matching

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-router-unreserved-escapes)
- **Severity**: low (two components disagreeing about which resource a path names)
- **Symptom**: `/%61dmin` matched no route of `/admin`, while a component in front that decodes the unreserved
  escapes sees `/admin`.
- **Minimal repro**: `UriRouterEscapesTest`.
- **Cause**: `UriRouter` matched the templates on the path as it was sent.
- **Fix**: `UriRouter.normalize` decodes the escapes of unreserved characters (RFC 3986 §2.3) and upper-cases the hex
  digits of the others (§6.2.2.2) before the templates are tried; an escaped `/` stays an escape.
## BUG-20270101-170 — UriInfo took its absolute URI from a Host header of any shape

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-uri-info-host)
- **Severity**: low (a header of the client in the URIs the application reads and writes links from)
- **Symptom**: when the transport hands over a path only, `UriInfo.getRequestUri()` and the base URI were built as
  `scheme://` + the `Host` header + the path. A header that held a path, a query, a fragment or user information
  became part of the URI.
- **Minimal repro**: `CassiniUriInfoHostTest`.
- **Cause**: the header was concatenated as it came.
- **Fix**: the header is used only when it is `host[:port]` (a registered name or a bracketed IP literal); any other
  one is read as no header, and `127.0.0.1` stands in, as for a request without one.
## BUG-20270101-171 — JDK transport: a stream whose headers could not be sent kept every event in memory

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-jdk-closed-stream)
- **Severity**: low (memory held for a client that left)
- **Symptom**: `JdkHttpExchange.openForStreaming` answered no sink when the server could not send the headers, the
  client being gone: the caller fell back to buffered mode and kept every event of a Server-Sent Events response until
  the application closed it, which nothing told it to do.
- **Minimal repro**: `JdkHttpStreamingTest.aStreamThatCannotStartIsClosed`.
- **Cause**: the `IOException` of `sendResponseHeaders` returned `null`, which means "fall back to buffered mode".
- **Fix**: a sink closed from the start, as `cassini-servlet` answers: a send fails at once and a broadcaster drops it.
  A header the transport refuses still gives no sink.
## BUG-20270101-172 — An SSE broadcaster dropped a blocked subscriber only at the next broadcast

- **Date**: 2027-01-01
- **Status**: FIXED (fix/cassini-sse-broadcast-timer)
- **Severity**: low (a stage that never completes, and a thread held for a client that reads nothing)
- **Symptom**: the bound on a send to a subscriber (`io.vidocq.cassini.sse.broadcastTimeout`) was checked when the next
  broadcast came. A send that blocked, and no broadcast after it, kept the stage `broadcast` returned open, and the
  subscriber, for as long as the client stayed connected.
- **Minimal repro**: `SseBroadcastIsolationTest.aBlockedSubscriberIsDroppedWithoutAnotherBroadcast`.
- **Cause**: nothing watched a send that was already blocked.
- **Fix**: a shared watchdog thread schedules one task per send and cancels it when the send ends; when it fires and the
  send is still the current one, the subscriber is dropped as `broadcast` drops it (closed on a thread of its own, the error
  and close listeners told, the stages of its events completed).
## BUG-20270101-168 — A trailing slash reaches the resource of an exact or extension constraint of the Servlet container

- **Date**: 2027-01-01
- **Status**: DOCUMENTED (fix/cassini-docs-transport-limits): the behaviour is kept, see the decision below
- **Severity**: medium (a constraint that does not cover the path it guards, in a Servlet container)
- **Symptom**: with `cassini-servlet`, `GET /api/admin/` runs the resource of `/api/admin`: `UriRouter` drops one
  trailing slash before the templates are tried. A container decides its security constraints and filter mappings on the
  path as it came, and an exact (`/api/admin`) or extension (`*.json`) `url-pattern` does not match `/api/admin/`.
- **Minimal repro**: `UriRouter.matchAll("GET", "/x/")` returns the route of `/x`; a constraint on `/api/admin` in
  `web.xml` does not cover `/api/admin/`.
- **Cause**: two rules that do not meet: the matching of a trailing slash (Jakarta REST 4.0 §3.7.2, kept by the TCK),
  and the exact match of the Servlet container (Servlet 12.2).
- **Fix**: none in the code: refusing a trailing slash in Servlet mode breaks resources that clients call with one, and
  a deployment-time check cannot read the constraints of the container. The Usage page tells to protect REST resources
  with prefix patterns or with `@RolesAllowed`. To decide: refuse the trailing slash in `cassini-servlet` by default.

## BUG-20270101-169 — The JDK transport has no read deadline, no write deadline and no connection cap

- **Date**: 2027-01-01
- **Status**: DOCUMENTED (fix/cassini-docs-transport-limits): no default is imposed, see the decision below
- **Severity**: low (slow or idle clients hold threads and sockets; only a transport meant for tools and tests)
- **Symptom**: `cassini-jdk-http` starts `com.sun.net.httpserver.HttpServer` with no limit on the time a request takes
  to arrive, on the time a response takes to leave, or on the connections.
- **Minimal repro**: none: the JDK server reads its limits from system properties when it loads.
- **Cause**: the JDK server's defaults.
- **Fix**: none in the code: the properties are process-wide and read once, so that Cassini setting them would change
  every other `HttpServer` of the process, and at a time that may be too late. The Configuration page says so and points
  to `cassini-chappe` for an untrusted network. To decide: set defaults when no operator value exists.


## BUG-20270102-20 — The JDK transport listened on more than the loopback without saying it sets no deadline and no connection cap

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-jdk-wide-listen-warning)
- **Severity**: low (operator information)
- **Module**: `cassini-jdk-http`
- **Symptom**: `cassini-jdk-http` serves with the JDK `HttpServer`, which sets no deadline on reading a request or on
  writing a response and no cap on the connections it holds. Started on every address (`JdkHttpAdapter.serve(port)`,
  `SeBootstrap` with a `host` other than the loopback), it said nothing of it: a slow or idle peer keeps its
  connection, and its virtual thread, as long as it likes.
- **Minimal repro**: `JdkHttpWideListenWarningTest`: a server on every address, and on a non-loopback address of the
  host, logs one `WARNING`; a server on the loopback logs none.
- **Cause**: nothing told the operator that the transport is meant for the loopback, for tools and tests.
- **Fix**: `JdkHttpAdapter.start` logs one `WARNING` on `io.vidocq.jakartaee.cassini.jdkhttp.JdkHttpAdapter` when the
  server's address is not a loopback address. It names the missing deadlines and cap, and the two ways out:
  `cassini-chappe`, or the `sun.net.httpserver.*` system properties (`maxReqTime`, `maxRspTime`, `maxConnections`,
  `maxIdleConnections`). Nothing is set: a system property is global to the process.

## BUG-20270102-21 — A security constraint on an exact or an extension pattern did not cover a REST path with a trailing slash

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-constraint-trailing-slash)
- **Severity**: medium (a constraint that looks complete leaves a path open)
- **Module**: `cassini-servlet`, and Foy (`foy-core`) for the report
- **Symptom**: a Jakarta REST application matches `/api/admin/list/` and `/api/admin/list` to the same resource
  (Jakarta REST 4.0 section 3.7.2). A servlet container does not: a `<security-constraint>` on the exact pattern
  `/api/admin/list`, or on the extension pattern `*.json`, does not match the path with a trailing slash, and the REST
  servlet served it without the constraint. A prefix pattern (`/api/admin/*`) and `@RolesAllowed` cover both. Nothing
  told the author of the constraint.
- **Minimal repro**: `RestServletConstraintWarningTest` (Foy): an exact or an extension constraint under the mapping of
  a REST servlet is reported at deployment, a prefix constraint and a servlet that is no REST servlet are not;
  `RestServletConstraintsTest`; `CassiniServletInitializerTest.theServletNamesItsApplicationAsJakartaRestDoes`.
- **Cause**: the Servlet matching rules and the Jakarta REST path rules differ on a trailing slash, and the deployment
  did not compare the constraints with the mapping of the REST servlet.
- **Fix**: Foy, which sees the constraints of the deployment, logs one `WARNING` per constraint pattern (exact or
  extension) that falls under a prefix or root mapping of a REST servlet: it names the pattern, the servlet and its
  mapping, says that the same path with a trailing slash is not covered, and advises a prefix pattern or
  `@RolesAllowed`. A REST servlet is known by what Jakarta REST 4.0 section 2.3.2 gives it (the init parameter
  `jakarta.ws.rs.Application`, the servlet name `jakarta.ws.rs.core.Application`), so Foy names no REST implementation;
  `CassiniServletInitializer` sets that init parameter on the servlet it registers. The constraint itself is
  unchanged: this is a report, not a change of what is enforced.

## BUG-20270102-22 — The client had no default timeout: a server that said nothing held the call for ever

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-client-default-timeouts)
- **Severity**: medium (a blocked thread and its request, for every call to a server that stops answering)
- **Module**: `cassini-client`
- **Symptom**: a `ClientBuilder` without `connectTimeout` and `readTimeout` set no bound on the connection, on the
  response headers or on the silence of the body: a server that accepted the connection and sent nothing held the call,
  and the request of the caller, for ever.
- **Minimal repro**: `ClientTimeoutsTest` (`cassini-client`, `client` and `client.internal`): a server that sends no
  headers, a body that falls silent, an event stream that stays silent between its events, a body that keeps coming
  past a call deadline, the defaults and the value `0`.
- **Cause**: the three waits were optional and unset by default.
- **Fix**: defaults of 30 s to connect, 30 s for the response headers and 60 s of silence within a response body,
  except on a `text/event-stream` response; `readTimeout` keeps its meaning (headers and silence of the body) and
  replaces both defaults; the properties `io.vidocq.cassini.client.headersTimeout`, `...bodyIdleTimeout` and
  `...callTimeout` (milliseconds, client or system property, `0` for no bound) set each alone, and the call timeout, the
  whole call, headers and body together, has no default. Behaviour change: a call that waits longer than a default now
  fails with a `ProcessingException` caused by an `HttpTimeoutException`; `0` keeps the old wait.

## BUG-20270102-23 — The hostname verifier ran only when the TLS engine reported the end of the handshake

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-client-hostname-verifier-handshake)
- **Severity**: medium (a connection with no check of the host at all)
- **Module**: `cassini-client`
- **Symptom**: with a `hostnameVerifier`, the client drops the JDK's own endpoint identification and called the verifier
  from the wrapper of the TLS engine, when a `wrap` or an `unwrap` returned the handshake status `FINISHED`. An engine
  that never reports that status in a result let the connection carry application bytes with no check of the host.
- **Minimal repro**: `HostnameVerifierHandshakeTest` (`client.internal`): an engine that never reports `FINISHED` and
  writes or reads application bytes; a trust manager check with an engine that rejects the host, has no host, or
  comes without an engine; `TlsConfigurationTest`.
- **Cause**: the check hung on one status of one result.
- **Fix**: where the client builds the trust managers (a `trustStore`, a `keyStore`, or the JDK's default material), a
  delegating `X509ExtendedTrustManager` calls the verifier in `checkServerTrusted` with the engine, during the handshake,
  after the chain check, with a session that holds the validated chain; an unknown host, or a check without an engine or
  a socket, is refused. For an `sslContext` the caller gives, whose trust managers cannot be reached, the engine calls the
  verifier at `FINISHED` or before any application byte goes through (`wrap` consumed or `unwrap` produced some), failing
  closed. The engines of both drop the JDK's identification, because the verifier replaces it, and only there.

## BUG-20270102-24 — A request pipelined behind a HEAD of an event stream was read while the resource method still ran

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-chappe-stream-release)
- **Severity**: medium (two requests of a connection under one request object)
- **Module**: `cassini-chappe`
- **Symptom**: on the Chappe transport over HTTP/1.1, a resource method that streams a response (an `SseEventSink`)
  runs on a thread of its own after the response head went out. Chappe never reads the body of the answer to a `HEAD`,
  so it released it at once and read the next request pipelined on the connection into the `Request` object the method
  still reads.
- **Minimal repro**: `StreamedResponseReleaseTest`: a `HEAD` of a stream whose method runs 800 ms, and a `GET` pipelined
  behind it on the same connection: the `GET` was handled before the method ended.
- **Cause**: the body Cassini handed Chappe for a streamed response had the default `release()`, which waits for nothing.
- **Fix**: `DispatchBoundBody` wraps that body (HTTP/1.1 only): its `release()` closes the stream, so that the next write of
  the method fails, then waits for the dispatch to end, at most `io.vidocq.cassini.chappe.streamEndTimeout` milliseconds
  (5000 by default), as Foy's hold does for the Servlet bridge. Past the bound it logs a `WARNING` and interrupts the
  connection's thread, which Chappe reads as a reason to close the connection instead of reusing it.

## BUG-20270102-25 — Nothing counted the request entities Cassini holds across requests

- **Date**: 2027-01-02
- **Status**: FIXED (fix/cassini-request-entity-budget)
- **Severity**: medium (memory proportional to the requests in flight)
- **Module**: `cassini-core`, `cassini-chappe`
- **Symptom**: Cassini reads the entity of a request whole (`RequestBodies.readWhole`), whatever the type of the
  parameter, and bounds each request (10 MiB, Chappe's `maxRequestSize` or `io.vidocq.cassini.maxEntitySize`). Nothing
  counted the bytes across requests, and a read gives its bytes back to the transport's windows: 100 streams of one HTTP/2
  connection at 10 MiB are about 1 GiB for one connection. An `InputStream` parameter was a copy of the whole body too.
- **Minimal repro**: `RequestEntityBudgetDispatchTest` (`cassini-core`): requests that hold 100 bytes each under a budget
  of 400 bytes, then one more; a body past the share of its address; a body read in chunks; the `InputStream` parameter.
- **Cause**: the bound was per request, and the entity was always read whole.
- **Fix**: `RequestEntityBudget`, the shape of Chappe's `GrpcServerInflateBudget`: 256 MiB for the server
  (`io.vidocq.cassini.requestEntityBudget`, `0` for none), a quarter for one client address (IPv4 address or IPv6 /64).
  Each request holds an `EntityLease` that reserves the room for each piece of the body before it keeps it and gives
  everything back when the request ends (`RequestCompletion`); a read that does not fit fails with `503` and
  `Retry-After` (the server) or `413` (the address), nothing waits. An `InputStream` entity parameter is the transport's
  stream, unread, uncopied and uncounted, bounded by `BoundedStream` on a transport that does not bound the body.
  `ChappeHttpExchange.remoteAddress()` gives the address of Chappe's request, which the share needs (it returned `null`).
  The Chappe documentation gave the connection window times `maxConnections` as the worst case of memory: it is the worst
  case of unread bytes, and the bytes a handler keeps after its read are not bounded by it.
