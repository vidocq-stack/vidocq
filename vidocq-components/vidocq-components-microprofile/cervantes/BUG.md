# BUG.md — Cervantes

Reproducible bugs (internal issue, regression, incorrect behavior not yet fixed).
Entry format: `short id · date · symptom · minimal repro · cause hypothesis · status`.

---

## BUG-20270101-215 — The locator guard reads the inherited declaration and the generated class, not the locator that runs

- **Opening date**: 2027-01-01
- **Status**: FIXED (fix/cervantes-locator-guard-implementation)
### Symptom

1. A sub-resource locator declared on an interface or a superclass with `@PermitAll` (or a looser `@RolesAllowed`), and
   overridden without annotation in a class that carries `@RolesAllowed` or `@DenyAll`, ran for anyone: the guard read the
   inherited declaration only.
2. A locator a bean inherits from a superclass, the bean class carrying `@RolesAllowed`, ran for anyone when the object
   the previous locator returned was a container-generated class (`<Bean>_ClientProxy`, `<Bean>$$Intercepted`): the
   annotation of the bean class was not read. The same bean returned as a plain instance was protected, and so were
   resource methods.

### Minimal repro

`CervantesLocatorGuardTest.theClassConstraintAppliesToALocatorDeclaredOnAnInterfaceWithPermitAll`,
`...OnASuperclassWithPermitAll` and `theClassConstraintOfABeanAppliesThroughItsContainerGeneratedClass`, red before
the fix.

### Cause

Cassini hands the guard the declaration that carries the JAX-RS annotations (Jakarta REST 3.6) and the runtime class of
the object. `effectiveConstraint` returns at once when that declaration carries `@PermitAll` or `@RolesAllowed`, and
reads the class-level annotation of the runtime class, which a generated class does not have.

### Fix

`CervantesLocatorGuard` reads, for the class behind the generated ones (recognised by name, as Cassini does for a
resource method), the method that runs: the most specific non-bridge method of the hierarchy with the same name and
fitting parameter types. The rules of a resource method then apply to it. Cassini is not changed.
## BUG-20270101-216 — Security annotations of a non-generic interface method are missed when a generic superclass implements it

- **Opening date**: 2027-01-01
- **Status**: FIXED (fix/cervantes-generic-superclass-implements-interface)
### Symptom

`ItemResource extends CrudBase<Item> implements Secured`, `Secured.create(Item)` carrying `@RolesAllowed`, and the
method that runs the generic `CrudBase.create(E)`: the route got no authorization filter (`NONE`), and was served to
anyone.

### Minimal repro

`RolesAllowedGenericDeclarationsTest.aGenericSuperclassMethodThatImplementsANonGenericInterfaceMethod_takesItsAnnotation`
and `theClassLevelAnnotationOfThatInterface_applies`, red before the fix.

### Cause

`OverriddenDeclarations` resolved the type arguments on the candidate declaration only (a generic declaration
implemented by a typed method) and compared the result with the erased parameter types of the running method: the
reverse (a generic running method, a typed declaration) compared `Item` with `Object`.

### Fix

A declaration also matches when the parameter types of the running method, once the type arguments of the resource
class are in, are those of the declaration. Matching more declarations only adds constraints. Read through reflection;
the class-file path (`ClassFileDeclarations`), used when a generic signature names a class missing at run time, does
not match this direction yet.
## BUG-20270101-209 — The set of weak RSA keys already warned about has no bound

- **Opening date**: 2027-01-01
- **Status**: FIXED (fix/cervantes-warned-keys-bound)
### Symptom

Every distinct RSA key shorter than 2048 bits that a JWK Set holds is added to a process-wide set and logged once.
A JWK Set fetched from a remote location (up to 1 MiB, thousands of short keys, at each refresh) made the set, and the
log, grow without limit.

### Minimal repro

`WeakRsaKeyWarningTest.manyDistinctWeakKeysAreNotAllKeptNorAllWarned`: 300 distinct 512-bit keys gave 300 warnings.

### Cause

`WeakRsaKeys.WARNED` was never cleared and never bounded.

### Fix

At most 64 keys are kept and said; the next weak key writes one line saying that no more of them are listed, and
nothing after it. A key still warned about is accepted as before.
## BUG-20270101-210 — A bearer token on a request target that is no URI gives a 500 instead of a 401

- **Opening date**: 2027-01-01
- **Status**: FIXED (fix/cervantes-audit-path)
### Symptom

On Cassini over Chappe, a request whose target Chappe accepts but `java.net.URI` rejects (`/a|b`), with a bearer token,
answered 500 with an error stack trace in the log, instead of 401 (refused token) or the resource (accepted token).

### Minimal repro

`SecurityAuditTest.aRequestTargetThatIsNoUriDoesNotDecideTheOutcome`: the request context throws
`IllegalArgumentException` from `getUriInfo()`.

### Cause

`SecurityAudit.path` read the request URI for the audit line and caught `UnsupportedOperationException` and
`IllegalStateException` only; the `IllegalArgumentException` left the pre-matching filter before `abortWith(401)`.

### Fix

`SecurityAudit.path` catches any `RuntimeException` and writes `-`: the audit line never decides the outcome of a
request. The Cassini side (a pre-matching filter that reads the URI of such a target answers 400) is not changed here.

## BUG-20261224-53 — A weak RSA verification key is accepted silently

- **Opening date**: 2026-12-24
- **Status**: FIXED (fix/cervantes-jwt-alg-keysize)

### Symptom

An RSA verification key shorter than 2048 bits, read from a PEM (`mp.jwt.verify.publickey` or a `.location` file) or
from a JWK Set, was accepted without a word.

### Minimal repro

`WeakRsaKeyWarningTest`: a 1024-bit key read as a PEM, then as a JWK Set, produced no log record.

### Cause

`PemKeys` and `JwkParser` built the key from the JCA and never looked at its size.

### Fix

Warned, still accepted: MicroProfile JWT 2.x requires RS256 with 1024-bit keys ("RSA keys used for creating and
verifying RS256 signatures must be of 1024 or 2048 bits in length"), and the TCK's `RsaKeySignatureTest` signs with
one. `WeakRsaKeys` logs one `WARNING` per key (by modulus, so a JWKS refresh does not repeat it), logger
`io.vidocq.cervantes.internal.WeakRsaKeys`, with the size and the 2048-bit recommendation, never the key material.
EC keys were already limited to P-256, P-384 and P-521 (`JwkParser`; the JDK's EC provider for a PEM).

---

## BUG-20261224-52 — `mp.jwt.verify.publickey.algorithm` is compared by key family only

- **Opening date**: 2026-12-24
- **Status**: FIXED (fix/cervantes-jwt-alg-keysize)

### Symptom

With `mp.jwt.verify.publickey.algorithm=RS256`, a token signed with `RS384` or `RS512` by the configured key was
accepted; with `ES256`, so was one signed with `ES384` or `ES512` on a matching key. Unset, the six algorithms were
accepted, where MicroProfile JWT 2.2 names two: "If `mp.jwt.verify.publickey.algorithm` is not set then both `RS256`
and `ES256` must be accepted", and recommends the property as an allow-list of one algorithm.

### Minimal repro

`DefaultJwtValidatorTest.rejectsSameFamilyAlgorithmDifferentFromConfiguredOne`,
`acceptsOnlyRs256AndEs256WhenNoAlgorithmConfigured`, `acceptsTheConfiguredAlgorithmBeyondTheDefaultOnes`.

### Cause

`DefaultJwtValidator` compared `SignatureAlgorithm.family()` of the header's `alg` with the configured one, and checked
nothing when the property was unset.

### Fix

The header's `alg` must equal the configured algorithm. Unset, only `RS256` and `ES256` are accepted; `RS384`,
`RS512`, `ES384` and `ES512` need the property set to them. The error names the token's algorithm and the property.
`mp.jwt.decrypt.key.algorithm` was already compared exactly (`JweDecryptor`), and unset accepts `RSA-OAEP` and
`RSA-OAEP-256`, as the specification says: no change there.

---

## BUG-20261222-74 — A `crit` header is ignored

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/cervantes-fuzz
- **Found by**: review of the fuzz targets

### Symptom

A token, or an encrypted token, whose header listed a critical extension was accepted, though Cervantes understands
none (RFC 7515 §4.1.11, RFC 7516 §4.1.13).

### Minimal repro

`DefaultJwtValidatorTest.aCriticalExtensionIsRefused`, `JweHeaderRulesTest.aCriticalExtensionIsRefused`.

### Fix

A header with a `crit` member is refused.

## BUG-20261224-69 — `mp.jwt.verify.token.age` accepts a token without `iat`

- **Opening date**: 2026-12-24
- **Status**: FIXED on fix/cervantes-iat
- **Found by**: the review of BUG-20261222-75

### Symptom

With a maximum age configured, a token without `iat` was accepted: its age was never checked. MicroProfile JWT requires
the claim to be present when `mp.jwt.verify.token.age` is set.

### Minimal repro

`JwtClaimsValidatorTest.tokenAge_refusesATokenWithoutIat`.

### Fix

With a maximum age, a token without `iat` is refused. Without one, nothing changes.

## BUG-20261222-75 — `mp.jwt.verify.token.age` accepts a token issued in the future

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/cervantes-fuzz
- **Found by**: review of the fuzz targets

### Symptom

With a maximum age configured, a token whose `iat` lay far ahead had a negative age and stayed accepted until that
time plus the age.

### Minimal repro

`JwtClaimsValidatorTest.tokenAge_refusesATokenIssuedInTheFuture`.

### Fix

With a maximum age, an `iat` past now plus the clock skew is refused. A token without `iat` is still accepted.

## BUG-20261222-72 — A time claim past a `long` is read as another number

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/cervantes-fuzz
- **Found by**: fuzzing (`JwtFuzzTest#claims`)

### Symptom

`exp`, `iat` and `nbf` were read with `JsonNumber.longValue()`, which keeps the low 64 bits of a larger number. A
token whose `nbf` is past the range of a `long` could be accepted at once, one whose `exp` is past it could be refused
as expired, and `getExpirationTime()`, `getIssuedAtTime()` or an integral custom claim of that size answered another
number.

### Minimal repro

`JwtClaimsValidatorTest.aTimeClaimPastALongKeepsItsValue`, `DefaultJsonWebTokenTest.aNumberPastALongKeepsItsMeaning`.

### Fix

The claims are compared as `BigDecimal`. A time claim read back is the nearest `long`; an integral custom claim past a
`long` is returned as the `JsonNumber`. A `@Claim` injection point whose type cannot hold the number is left empty
(`ClaimResolverTest.aNumberTheTypeCannotHoldIsNotAnotherOne`).

## BUG-20261222-73 — A string claim of another type breaks the accessor that reads it

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/cervantes-fuzz
- **Found by**: reading the code while writing the fuzz targets

### Symptom

A token with `sub` and a numeric `upn`, `jti` or `iss` passed the validation, then `getName()`, `getTokenID()` or
`getIssuer()` threw a `ClassCastException`.

### Minimal repro

`DefaultJsonWebTokenTest.aStringClaimOfAnotherTypeIsAbsent`.

### Fix

`getClaim` answers `null` for `sub`, `jti`, `iss`, `upn` and `preferred_username` when the claim is not a string, as it
already does for a time claim that is not a number.

## BUG-20261221-50 — An `http(s)://` key location is read again from a system property at the first token

- **Opening date**: 2026-12-21
- **Status**: fixed 2026-12-21

### Symptom

For an `http://` or `https://` `mp.jwt.verify.publickey.location`, the lazy resolver read the location again from the
system property of the same name at the first token, and preferred it over the value MicroProfile Config had given
at start. When a source of higher ordinal (a custom `ConfigSource`, the boot properties of a test start) or a
`%profile.` key set another value, the keys came from the system property's address instead of the configured one.

### Minimal repro

`KeyResolversTest.httpLocation_isTheConfiguredOne_whateverTheSystemPropertySaysLater`: build the resolver with the
URL of one server, then set `-Dmp.jwt.verify.publickey.location` to the URL of another server serving another key.
The first token was checked with the other server's key, and the configured server was never called.

### Cause

`KeyResolvers.LazyHttpKeyResolver.detect` called `System.getProperty("mp.jwt.verify.publickey.location", …)`. It
served the MicroProfile JWT TCK harness, which rewrote that system property to its ephemeral port after the container
had started.

### Fix

The resolver fetches the location it was built with, the value of MicroProfile Config at start, and nothing else.
The TCK harness (`CervantesJwtDeployableContainer`) now picks its port and rewrites the key locations in the
configuration before the container starts. Behaviour change: a system property set after the start no longer
changes the key location.

---

## BUG-20261221-49 — The payload of a bearer token is parsed before its signature is checked

- **Opening date**: 2026-12-21
- **Status**: fixed 2026-12-21

### Symptom

Once a verification key is configured, `DefaultJwtValidator.validate` decoded the payload segment of any bearer token
and ran it through the JSON parser before it checked the signature. A token nobody signed thus fed the JSON parser
with any payload it liked: a payload that is no JSON was refused as `invalid JSON in JWT payload`, not as
`invalid signature`. The same happened under an unsupported `alg`.

### Minimal repro

`JwtRejectionPathsTest.aPayloadUnderABadSignature_isNeverParsed`: header `{"alg":"RS256"}`, payload `[1` (or `@@@`,
100 000 `[`, a 1 MiB string), a signature of 256 zero bytes. The refusal read `invalid JSON in JWT payload` (or
`invalid base64url in JWT payload`), where `invalid signature` was expected.
`aPayloadUnderAnUnsupportedAlgorithm_isNeverParsed`: `{"alg":"none"}` with payload `@@@` was refused for its
payload, not for its algorithm.

### Cause

`JwtParser.parse` read the header and the payload JSON in one step, and `ParsedJwt` carried the parsed claims. The
signature check needs neither: it covers the raw `header.payload` bytes.

### Fix

`JwtParser.parse` reads the header only (it names the algorithm and the key, and Champollion's nesting limit bounds
it) and keeps the payload segment as it came; `ParsedJwt` holds that segment instead of the claims.
`DefaultJwtValidator` checks the algorithm against the allow-list, resolves the key, verifies the signature, and only
then calls `JwtParser.readClaims`, which decodes and parses the payload. Behaviour change: a token under a bad
signature is refused as `invalid signature` whatever its payload holds.

---

## BUG-20261212-02 — A JWKS endpoint that stalls its body freezes every validation

- **Opening date**: 2026-12-12
- **Status**: fixed 2026-12-12

### Symptom

When the JWKS endpoint sent its headers and then stopped sending the body, every token validation hung, not only the
one that triggered the read. A failed read was also retried by every request, with no pause.

### Minimal repro

`JwksSourceTest.aBodyThatStallsAfterTheHeaders_isCutAtTheDeadline` (a socket that answers `200` with a
`Content-Length` of 1000, writes one byte, and holds): `fetch()` returned after 30 s, when the server gave up.
`JwksKeyResolverTest.aStalledRefresh_doesNotFreezeTheOtherRequests`, `aFailedRefresh_isNotRetriedByEveryRequest` and
`aFailedFirstLoad_isNotRetriedByEveryRequest` and, for an `http://` location,
`KeyResolversTest.anHttpLocationThatIsDown_isNotCalledByEveryRequest`: a second request waited on the refresh in progress; 31 fetches for 20
requests after one failure.

### Cause

`JwksSource.Http` read the body from an `InputStream` after `HttpClient.send` had returned; `HttpRequest.timeout`
bounds the connection and the headers only. `JwksKeyResolver.refresh` fetched under `ReentrantLock.lock()`, so once
the snapshot was older than the refresh interval every request queued behind one stalled fetch, and nothing recorded
a failure.

### Fix

The HTTP fetch, body included, runs under one deadline (the 5 s timeout) and is cancelled when it passes. A refresh
of an existing snapshot takes the lock with `tryLock`: one request fetches, the others keep serving the old snapshot.
After a failed fetch nobody retries before `minRefreshInterval` (15 s) has passed; a failed first load is refused at
once during that time. The same single fetch and backoff apply to the first read of an `http(s)://` location, which
detects the format (JWKS or PEM): the document it fetched seeds the first snapshot, so it is read once, not twice.
The deadline holds for an interrupted caller too (the fetch is cancelled and not waited for), and a clock that steps
backwards does not stretch the backoff. Not configurable.

---

## CERV-001 — JAX-RS security beans fail to wire on the module path (strict Java Modules)

- **Opening date**: 2026-06-02
- **Status**: ✅ FIXED 2026-06-02

### Symptom

On a strict module-path deployment (Vidocq runtime / Arago Docker), every request 500s and/or the
container's `@Initialized(ApplicationScoped.class)` observer chain aborts at boot. Errors:

- `Cannot obtain Lookup for io.vidocq.cervantes.jaxrs.JwtAuthenticationFilter. Ensure the module
  opens the package to io.vidocq.vauban.core`
- `Cannot obtain Lookup for io.vidocq.cervantes.cdi.internal.JwtAuthConfigProducer ...`
- When MP-JWT is **not** configured: `IllegalStateException: invalid MicroProfile JWT configuration
  (mp.jwt.verify.* ...)` thrown by the `JwtValidator` producer.

None reproduce on the class-path (TCK stays 206/206) — module boundaries don't apply there.

### Minimal repro

Deploy cervantes on the module path via a CDI container that instantiates `@Provider`/producer beans
by deep reflection (vauban). Separately: ship cervantes with **no** `mp.jwt.verify.*` configured.

### Cause

1. `cervantes-jaxrs` **exports** `io.vidocq.cervantes.jaxrs` but does not **open** it; `cervantes-cdi-vauban`
   exports but does not open `io.vidocq.cervantes.cdi.internal`. vauban-core instantiates the auth
   filter / DynamicFeature / producer beans via `privateLookupIn` + `setAccessible`, which needs the
   package **opened**, not just exported.
2. `JwtAuthConfigProducer.jwtValidator()` threw `IllegalStateException` when no verification key was
   configured, instead of producing `null`. The JAX-RS filter already treats a `null` validator as
   "MP-JWT off → anonymous", so the throw made that documented inert path unreachable (an app that
   ships cervantes but configures no `mp.jwt.*`, e.g. a dev/demo stack without an IdP, failed).

### Fix

- `cervantes-jaxrs/module-info`: `opens io.vidocq.cervantes.jaxrs to io.vidocq.vauban.core;`
- `cervantes-cdi-vauban/module-info`: `opens io.vidocq.cervantes.cdi.internal to io.vidocq.vauban.core;`
  (qualified opens — internal stays unexported as API; mirrors `knock-cdi-vauban`).
- `JwtAuthConfigProducer.jwtValidator()`: return `null` when no verification key is configured
  (inert filter); still throw on a key that is present but invalid (real misconfiguration).

Verified: **MP-JWT 2.1 TCK 206/206 PASS**; Arago Docker boots and serves with no IdP configured
(filter inert), and with Keycloak configured the OIDC acceptance suite stays green.

---

## CERV-002 — `JsonWebTokenContext` fails to wire on the module path (strict Java Modules)

- **Opening date**: 2026-06-03
- **Status**: ✅ FIXED 2026-06-03

### Symptom

With Keycloak configured (Arago `docker-compose.localdev.yml`), any request carrying a valid Bearer
token 500s on the JWT context:

```
Cannot obtain Lookup for io.vidocq.cervantes.cdi.JsonWebTokenContext. Ensure the module opens the
package to io.vidocq.vauban.core: opens io.vidocq.cervantes.cdi to io.vidocq.vauban.core;
```

Does not reproduce on the class-path (TCK stays 206/206) — module boundaries don't apply there. This
is the same family as CERV-001, but the **exported** (not `.internal`) package `io.vidocq.cervantes.cdi`
was missed: its `@RequestScoped` `JsonWebTokenContext` is also instantiated by vauban-core via
`privateLookupIn`, so `exports` alone is insufficient.

### Minimal repro

Deploy cervantes on the module path with `mp.jwt.verify.*` configured, then call any
`@Inject JsonWebToken` / `@Context SecurityContext` resource with a valid Bearer (e.g. Arago
`GET /api/oidc/me`). Only the module path (docker compose) triggers it; classpath/TCK stay green.

### Cause

`cervantes-cdi-vauban` **exports** `io.vidocq.cervantes.cdi` but did not **open** it. CERV-001 opened
`io.vidocq.cervantes.cdi.internal` (the producers) but `JsonWebTokenContext` lives in the parent
package `io.vidocq.cervantes.cdi`, which stayed export-only.

### Fix

- `cervantes-cdi-vauban/module-info`: add `opens io.vidocq.cervantes.cdi to io.vidocq.vauban.core;`
  (alongside the existing `.internal` open; mirrors `knock-cdi-vauban`).

Verified: Arago `docker-compose.localdev.yml` — `GET /api/oidc/me` with a Keycloak Bearer for the
seeded speaker returns **200** with the resolved identity (was 500). MP-JWT 2.1 TCK still 206/206.

---

## CERV-003 — `org.eclipse.microprofile.jwt` module declares no read edges (strict Java Modules)

- **Opening date**: 2026-06-03
- **Status**: ✅ FIXED 2026-06-03

### Symptom

After CERV-002, with Keycloak configured, a request with a valid Bearer 500s the moment the JWT
claims are read:

```
java.lang.IllegalAccessError: class org.eclipse.microprofile.jwt.Claims (in module
org.eclipse.microprofile.jwt) cannot access class jakarta.json.JsonObject (in module jakarta.json)
because module org.eclipse.microprofile.jwt does not read module jakarta.json
```

Does not reproduce on the class-path (the unnamed module reads everything). The next two
runtime accesses (`jakarta.cdi`, `jakarta.inject`) would fail the same way as soon as `@Claim` /
`ClaimLiteral` load.

### Cause

`cervantes-mp-jwt-api` repackages the official MP JWT 2.1 API as an explicit module
`org.eclipse.microprofile.jwt`, but its `module-info` declared **only exports, no requires** (a
deliberate but wrong choice — the comment claimed consumers would declare the spec's real
dependencies). Readability is per-module of the *referencing* class: the spec's OWN bytecode
references `jakarta.json` (`Claims`/`JsonWebToken`), `jakarta.cdi` (`@Claim` is `@Nonbinding`,
`ClaimLiteral extends AnnotationLiteral`) and `jakarta.inject` (`@Claim` is `@Qualifier`). Consumers
reading those modules does not give *this* module the read edge.

### Fix

- `cervantes-mp-jwt-api/module-info`: `requires static jakarta.json; requires static jakarta.cdi;
  requires static jakarta.inject;`. `static` — mandatory only to compile this module-info (resolved
  via three new `provided` deps: champollion-api, jakarta.enterprise.cdi-api, jakarta.inject-api), but
  NOT forced onto consumers (cervantes-api/core use no CDI and must not have to put jakarta.cdi/inject
  on their module path). At runtime the read edge activates whenever the target module is resolved,
  which it always is in a real MP-JWT deployment.
- `cervantes-mp-jwt-api/pom`: add the three `provided` deps above for module-info resolution only.

`requires transitive` was tried first and rejected: it forced jakarta.cdi/inject onto cervantes-api
(no-CDI), failing its compile with "module not found".

Verified: Arago `docker-compose.localdev.yml` — `GET /api/oidc/me` with a Keycloak Bearer returns
**200**. MP-JWT 2.1 TCK still 206/206 (class-path unaffected).

---

## CERV-004 — Unrecognised `mp.jwt.decrypt.key.algorithm` fails every encrypted token at request time

- **Opening date**: 2026-10-04
- **Status**: ✅ FIXED 2026-10-04 (commit c8b4b6c)

### Symptom

With `mp.jwt.decrypt.key.algorithm` set to a value Cervantes does not recognise (for instance
`rsa-oaep`, `RSA-OAEP-512` or `A128KW`), the application started normally, then rejected every
encrypted (JWE) token at request time. No error at startup; the misconfiguration only showed up as
401 responses.

### Minimal repro

Configure a valid `mp.jwt.decrypt.key.location` and `mp.jwt.decrypt.key.algorithm=rsa-oaep`, start
the application, send any JWE bearer token. Found while reviewing the English documentation (FA2).

### Cause

The configured value was compared to the token's `alg` header at each decryption, but never
validated against the supported algorithms (`RSA-OAEP`, `RSA-OAEP-256`) when the validator was built.

### Fix

`JwtAuthConfigProducer.configuredDecryptAlgorithm` checks the value against
`JweDecryptor.SUPPORTED_ALGORITHMS` (exact, case-sensitive names) when the validator is built, and
`CervantesClaimExtension` builds the validator in its `@Validation` phase, so the container fails to
start with a message naming the property, the bad value and the supported list. Covered by
`FailFastStartupTest`.

## CERV-005 — On a pull request, the CI TCK run tested `main`, not the pull request

- **Opening date**: 2026-10-07
- **Status**: ✅ FIXED 2026-10-07

### Symptom

The pull-request CI renames the reactor version (`versions:set` to `0.4.0-PR<n>.<sha>`), installs
it, then runs `mvn -P tck,tck-official -pl cervantes-tck test`. The TCK passed, but against the
Cervantes `0.4.0-SNAPSHOT` jars published from `main`, not against the pull request.

### Minimal repro

In a copy of the repository: `./mvnw versions:set -DnewVersion=0.4.0-SIMCI -DprocessAllModules=true`,
`./mvnw install -DskipTests`, then
`./mvnw -P tck,tck-official -pl cervantes-tck dependency:list -DincludeGroupIds=io.vidocq.cervantes`:
every Cervantes artifact resolves at `0.4.0-SNAPSHOT`.

### Cause

`cervantes-tck/pom.xml` pinned `<cervantes.version>0.4.0-SNAPSHOT</cervantes.version>`.
`versions:set` only rewrites the project and parent versions, never a property, so the TCK kept
resolving the snapshot. Found because the same pin in humboldt-tck made the humboldt pull-request
CI fail a Telemetry 2.2 test that only the pull request passes.

### Fix

`<cervantes.version>${project.version}</cervantes.version>`: the TCK now resolves the reactor's own
version (same repro gives `0.4.0-SIMCI` everywhere). Unchanged for a local build, where it still
resolves `0.4.0-SNAPSHOT`.

## CERV-006 — `cervantes-cdi-vauban` uses `jakarta.json` without reading it (cervantes#21)

- **Opening date**: 2026-10-08
- **Status**: ✅ FIXED 2026-10-08 (89d1d5c)

### Symptom

`io.vidocq.cervantes.cdi.internal.ClaimResolver` maps claims to JSON-P values (`jakarta.json.Json`,
`JsonValue`, `JsonString`, ...), but the module descriptor of `io.vidocq.cervantes.cdi.vauban` has no
`requires jakarta.json`. `cervantes-core` reads `jakarta.json` only through a non-transitive
`requires`, so nothing gives the module that read edge.

### Minimal repro

Move `cervantes-cdi-vauban/src/main/module-info/module-info.java` to `src/main/java/` and build:
javac compiles the module's code against its descriptor and rejects every `jakarta.json` import
(package not visible). Equivalently, `jar --describe-module` of the produced jar lists no
`requires jakarta.json`.

### Cause

The late module-info workaround compiled `module-info.java` alone at `prepare-package`, after the
code was compiled on the class path, so javac never checked the code against the descriptor and the
missing read edge went unnoticed.

### Fix

- `89d1d5c` — `cervantes-cdi-vauban/module-info`: `requires jakarta.json;`, and the module-info
  moves back to `src/main/java` so javac checks the code against it. `ModuleDescriptorTest` reads
  `target/classes/module-info.class` and asserts the edge; run on `main`'s late-compiled
  descriptor it fails with `must require jakarta.json, requires = [... no jakarta.json ...]`.
- `82bbd31` — the late module-info workaround is removed from `cervantes-core` and
  `cervantes-jaxrs` too (test-only `--add-exports`/`--add-reads` for the `cervantes-jaxrs` test
  doubles), so a missing read edge now fails the build.

Verified: `clean verify` gives the same test counts as `main` per module (cervantes-cdi-vauban
+1, the new test); `jar --describe-module` is identical for every jar except
cervantes-cdi-vauban gaining `requires jakarta.json`; MP JWT 2.2 TCK 208/208 PASS.

## CERV-007 — `@Claim` injection unsatisfied on a class path (cervantes#24)

- **Opening date**: 2026-10-09
- **Status**: ✅ FIXED 2026-10-09

### Symptom

On a class path (Weld SE, an application server such as OpenLiberty, any WAR), a deployment with an
`@Inject @Claim(...)` injection point fails with an unsatisfied dependency: the Cervantes CDI
extension never runs. Under Weld SE, the producers, `JsonWebTokenContext`, the authentication filter
and the `@RolesAllowed` feature are not discovered either.

### Minimal repro

`jar tf cervantes-cdi-vauban-*.jar | grep META-INF`: no
`META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension`, and no
`META-INF/beans.xml` in `cervantes-cdi-vauban` nor in `cervantes-jaxrs`.

### Cause

`CervantesClaimExtension` was registered only through `provides` in the module descriptor, which a
class path ignores. Vauban, on the module path, hid the gap; every test and the TCK run on Vauban.
Without `beans.xml` the jars are implicit bean archives, which Weld SE does not scan by default.

### Fix

`META-INF/services/...BuildCompatibleExtension` lists the extension, and both jars ship a
`META-INF/beans.xml` (`bean-discovery-mode="annotated"`). `ClassPathRegistrationTest` checks that the
services file lists exactly what the descriptor provides and that the archive is explicit;
`BeanArchiveTest` does the same for `cervantes-jaxrs`. Both fail on `main` (`missing
target/classes/META-INF/...`). The Weld SE and Open Liberty integration tests are in
`cervantes-it-other-containers` (CERV-008).

## CERV-008 — Cervantes does not deploy under Weld or Open Liberty (cervantes#24)

- **Opening date**: 2026-10-10
- **Status**: ✅ FIXED 2026-10-10

### Symptom

With the CERV-007 fix in, a Weld SE deployment still fails:
`WELD-001408: Unsatisfied dependencies for type JsonWebToken with qualifiers @Default`. Weld first
skips `JsonWebTokenContext`, `JsonWebTokenProducer`, `JwtAuthenticationFilter` and
`RolesAllowedDynamicFeature` with an INFO message:
`WELD-000119: ... Type io.vidocq.vauban.api.ProxyLink not found`. Open Liberty fails the same way
(`CWWKZ0002E`).

### Minimal repro

`cervantes-it-weld` (`WeldPortabilityTest`) on `main`; on Liberty, `cervantes-it-openliberty` with
`vauban-api` excluded from the WAR: 5/5 red.

### Cause

The Vauban build weaves a `protected <init>(io.vidocq.vauban.api.ProxyLink)` entry constructor into
every normal-scoped bean, and `vauban-api` was `provided` (`requires static`), so it is absent
outside Vauban. Same cause as Knock's BUG-20261010-01 and Heisenberg's BUG-006.

### Fix

`vauban-api` is a runtime dependency of `cervantes-cdi-vauban` and `cervantes-jaxrs` (plain
`requires`), with its Jakarta CDI dependencies excluded. Covered by `cervantes-it-weld` (5 tests) and
`cervantes-it-openliberty` (5 tests over HTTP).

## CERV-009 — `ParsedJwt` compares its byte arrays by identity and prints the raw token

- **Opening date**: 2026-10-28
- **Status**: ✅ FIXED 2026-10-28

### Symptom

Two `ParsedJwt` values decoded from the same compact token were not equal and had different hash
codes, and `toString()` printed `[B@…` identities plus the whole raw token — a bearer credential —
so any log of the value would leak it. Reported by SonarQube (java:S6218).

### Minimal repro

`ParsedJwtTest`: build two `ParsedJwt` with equal header, claims, byte arrays and raw token;
`assertEquals` fails, and `toString()` contains the raw token.

### Cause

`ParsedJwt` is a record with `byte[]` components: the generated `equals`, `hashCode` and `toString`
use the array references and print every component.

### Fix

`ParsedJwt` overrides `equals` and `hashCode` with `Arrays.equals` / `Arrays.hashCode`, and
`toString()` prints the header, the claims and the array lengths, never the raw token. Regression
test: `ParsedJwtTest`.

## CERV-010 — Cassini reads the JAX-RS filters' annotations by reflection at startup
- **Date**: 2026-11-02 — **Status**: FIXED (feat/provider-descriptors)
- **Symptom**: the Vidocq reflection audit shows `FilterEntry` reading `@Priority`, `@PreMatching` and the name bindings of `JwtAuthenticationFilter` and `RolesAllowedDynamicFeature` by reflection at startup, because `cervantes-jaxrs` ships no Cassini provider descriptor.
- **Fix**: `cervantes-jaxrs` runs `cassini-processor` (cassini-api in `provided` scope, `requires static io.vidocq.cassini.api`) and declares `provides io.vidocq.cassini.spi.gen.ProviderDescriptor` for both providers. A runtime without Cassini still resolves the module: a `provides` whose service module is only `requires static` and absent is not checked, and nothing loads the generated classes. `CassiniProviderDescriptorsTest` checks that `module-info` provides every descriptor the processor lists. Audit application: `FilterEntry` reflective calls 80 → 40 at startup; MP JWT TCK 208/208.

## CERV-011 — The `mp.jwt.*` configuration is only checked when the container runs the extension again at start (cervantes#52)

- **Opening date**: 2026-11-13
- **Status**: ✅ FIXED 2026-11-13 (branch `fix/jwt-config-start-check`)

### Symptom

On a container that runs its build compatible extensions when the application builds and not again
when it starts (Vauban with Vidocq/vauban#288), an invalid `mp.jwt.*` configuration no longer stops
the start: the application starts, and every request answers 500. Measured in cervantes#52 with the
extension cycle skipped at start and an invalid `mp.jwt.verify.publickey`.

### Minimal repro

`FailFastStartupTest`: build a `VaubanContainer` with the beans of `cervantes-cdi-vauban` and
without `CervantesClaimExtension`, with `mp.jwt.verify.publickey.algorithm=rs256` (or an unreadable
key). Before the fix the container starts; a `DeploymentException` is expected.

### Cause

The check lived in `CervantesClaimExtension.validateJwtConfiguration`, a `@Validation` method that
returned early at build time (`ExtensionPhase.isBuildTime()`, through `BuildPhase`). It therefore ran
only because Vauban ran every extension again at each start. Its Javadoc ruled out a `Startup`
observer because Vauban swallowed the exceptions of lifecycle observers; that has not been true
since vauban#97, which fails the boot.

### Fix

The check is `JwtConfigurationCheck`, a `@Dependent` bean of `cervantes-cdi-vauban` that observes
`jakarta.enterprise.event.Startup` and throws a `DeploymentException` carrying the message of
`JwtAuthConfigProducer.createValidator`. It is listed in `META-INF/vauban-beans.list` and found by
any container that scans the bean archive, so it needs no extension. The extension has no
`@Validation` method any more and no longer asks `ExtensionPhase.isBuildTime()`; `BuildPhase` is
removed. The rules "no verification key" and "no MicroProfile Config implementation" still mean
nothing to check.

The observer has priority `Interceptor.Priority.PLATFORM_BEFORE + 1`, not `PLATFORM_BEFORE`: Vauban
reads a priority of 0 on an observer as none declared and gives it the default priority
(`ObserverDisposerDiscovery`, `if (priority == 0)`), so at 0 the check ran after the observers of
the application. That is a Vauban bug, fixed there as its BUG-20261113-11; the check keeps 1 so that
it runs first on a Vauban without that fix too.

Verified: `FailFastStartupTest` and `JwtConfigurationCheckTest` (Vauban, with and without the
extension), `WeldFailFastStartupTest` (Weld SE 6.0 throws the `DeploymentException` of the check),
and by hand on Open Liberty 26.0.0.10 with `MP_JWT_VERIFY_PUBLICKEY_ALGORITHM=rs256` in the
environment of `cervantes-it-openliberty` (`SRVE0283E` with the message of the check, then
`CWWKZ0012I`: the application is not started). The TCK harness adds the bean next to the producer.
MP JWT TCK 208/208.


## CERV-012 — A cleartext `http://` JWKS location to a remote host answers every request 401 without a word

- **Opening date**: 2026-11-15
- **Status**: ✅ FIXED 2026-11-15 (branch `fix/jwks-http-at-start`)

### Symptom

With `mp.jwt.verify.publickey.location=http://<a host that is not loopback>/…`, the application starts and every
request with a token answers 401. No line says why. Found by the tutorial session of Vidocq.

### Minimal repro

`KeyResolversTest.cleartextHttpLocationToANonLoopbackHost_isRefusedWhenTheResolverIsBuilt` and
`JwtConfigurationCheckTest.cleartextHttpKeyLocationToARemoteHostFailsTheStart`: before the fix the resolver is built
and the start check passes.

### Cause

`JwksSource.fromLocation` refuses such a location (security audit F-05) with a clear message, but an `http(s)://`
location is read lazily, at the first validation: the refusal is a `JwtValidationException` that
`JwtAuthenticationFilter` turns into a bare 401. The start check (`JwtConfigurationCheck`) builds the resolver and never
reached that code. The opt-in property, `io.vidocq.cervantes.jwks.allowHttp`, was in no page.

### Fix

`KeyResolvers.fromLocation` checks the transport (`JwksSource.checkTransport`) when it builds the lazy resolver, with
no network access, so the start fails with a `DeploymentException` that names the location and the property. The
fetch itself stays lazy. The reference page documents the loopback rule and the property.

## CERV-013 — The TCK harness never ends a `@Dependent` resource

- **Opening date**: 2026-11-18
- **Status**: ✅ FIXED 2026-11-18 (branch `fix/vauban-bug-stack`, with Cassini's CASSINI-062 and Vidocq's
  BUG-20261118-01 of the same branch name)

### Symptom

In the MicroProfile JWT TCK harness, a `@Dependent` resource is never destroyed: its `@PreDestroy` never runs, and
each request leaves its instance with the container. The test harness only; the TCK verdicts do not change.

### Minimal repro

`CervantesHarnessBeanProviderTest.aResourceForARequestIsTheDelegatesWithItsRelease` (`cervantes-tck`, TestNG, under
`-Ptck,tck-official`): before the fix the release the delegate gives is `null`.

### Cause

Cassini asks for a resource with `BeanProvider.getRequestBean`, which returns it with what ends it (CASSINI-062).
`CervantesJwtDeployableContainer.CervantesHarnessBeanProvider` delegates `getBean`, `getResourceClasses` and
`contextualInstance` only, so the SPI's default served the resource and released nothing.

### Fix

The harness's provider delegates `getRequestBean` too. Its delegate is typed `BeanProvider`, which the test fills.

## BUG-20261123-48 — `CervantesClaimExtension` keeps the claim types in a field (reported, not reproduced)

- **Opening date**: 2026-11-23
- **Status**: NOT A BUG — closed 2026-11-23, regression test kept

### Symptom (reported)

A review found that `CervantesClaimExtension` collects the `@Claim` injection types in a field (`claimTypes`) at
`@Registration` and reads it at `@Synthesis`, while the workspace rule says "carry data in parameters, never in fields
of the extension": a frozen build would not replay the field.

### Minimal repro

`CervantesClaimInjectionTest.resolvesTypedClaimsFromTheRequestToken`, now run twice: the extension run at start, and a
start from the record `VaubanContainerBuilder.freezeExtensions` wrote. Frozen, `extensionsAtStart().ranAtStart()` is
empty and the eight claim injections (`String`, `Set<String>`, `Long`, `boolean`, `ClaimValue<String>`,
`Optional<String>`, `JsonObject`, `Provider<String>`) resolve as when the extension runs. Green before any change.

### Cause

None. The field carries data between two phases of the same run of the extension, which a freeze runs whole. What
must reach the start is the synthetic beans `@Synthesis` registers, which the record holds, and their creator,
`ClaimSyntheticCreator`, which reads the claim name from the `InjectionPoint` at start and needs no parameter. The rule
is about data the creator or a start observer needs: no extension instance exists at start to hold it.

### Fix

No code change. The parameterized test guards the frozen case.
---

## BUG-20261123-59 — The TCK script keeps a pre-monorepo block, and the root POM says pull requests run the TCK

- **Opening date**: 2026-11-23
- **Status**: FIXED in `8fc6307a8`

### Symptom

`run-official-tck-mp-jwt-2.2.sh` tested for `../cassini/cassini-tck` (the layout of the former repositories, side by
side in the workspace) and, when found, installed `cassini-tck` into the local repository. In the monorepo Cervantes
sits in `vidocq-components/vidocq-components-microprofile/`, so the test is always false: dead code that, in an old
workspace layout, would still install a Cassini artifact into `~/.m2`. The comment above `ci.tck.command` in
`cervantes/pom.xml` said "The TCK this repository's pull requests are gated on ... Read by the shared pr-validate
workflow": a pull request of the monorepo runs no TCK; the `TCK nightly` workflow reads the property.

### Minimal repro

`test -d vidocq-components/vidocq-components-microprofile/cassini/cassini-tck` is false in the monorepo, and
`cervantes-tck` does not depend on `cassini-tck` (removed with Vidocq/cassini#36).

### Cause

Left over from the migration into the monorepo (2026-11-20).

### Fix

The block is removed from the script (`bash -n` passes); the POM comment names the `TCK nightly` workflow and says a
pull request runs no TCK. Not fixed here: the script still runs `clean install -DskipTests` on the default local
repository (the BUG-20261123-57 pattern of Foy, Peano, Ibarra and Bodoni).

---

## BUG-20261123-57 — The TCK script installs the branch into the shared `~/.m2`

- **Opening date**: 2026-11-23
- **Status**: FIXED in `8fc6307a8`

### Symptom

`run-official-tck-mp-jwt-2.2.sh` ran `./mvnw -ntp clean install -DskipTests`, then the TCK, on the default local
repository, `~/.m2/repository`, which every build and session of the machine shares. A run from a branch replaced the
published Cervantes snapshot there: the other builds then resolved the branch's jars until the next snapshot
download. Same bug in the TCK scripts of Foy, Peano, Ibarra, Bodoni, Cyrano, Dirac, Grimm, Heisenberg, Humboldt, Knock
and Ravel.

### Minimal repro

`OfficialTckScriptTest` (`cervantes-tck`, default `-Ptck` run): the script, copied next to a `mvnw` that logs its
arguments, made two Maven calls without `-Dmaven.repo.local`.

### Cause

The script predates the workspace rule "never install into `~/.m2` from a branch build".

### Fix

Every Maven call of the script takes `-Dmaven.repo.local=<Cervantes folder>/.tck-repository
-Dmaven.repo.local.tail=$HOME/.m2/repository` (`TCK_LOCAL_REPOSITORY` moves the first): it installs and resolves there
first, and only reads `~/.m2`. `.tck-repository/` is git-ignored. Docs: `tck.adoc`.

---

## BUG-20261205-55 — A claim injected by value in an `@ApplicationScoped` bean is the first caller's, for everybody

- **Opening date**: 2026-12-05
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

`@Inject @Claim("upn") String upn` in an `@ApplicationScoped` or `@Singleton` bean gives every caller the claim of the
one whose request created the bean. Nothing said so: the application compiled, started, and mixed the identities of its
users. In a `@SessionScoped` bean the claim was accepted too, where the specification requires a refusal.

### Minimal repro

`ClaimScopeTest`: `anApplicationScopedBeanKeepsTheRawClaimOfItsFirstCallerAndTheClaimValueFollowsTheCaller` shows the
mix (alice, then bob, reads `alice`); the other tests failed with no warning and no `DeploymentException`.

### Cause

A claim is a `@Dependent` bean (MicroProfile JWT 2.1, "Injection of `JsonWebToken` claims via Raw Type, ..."): CDI
creates it once, with the bean that holds it. The extension looked at the types of the claims, never at the scope of
the beans. MicroProfile JWT 2.1 and 2.2, "Handling of Non-RequestScoped Injection of Claim Values":

- "MP-JWT implementations are required to support a claim value injection into @ApplicationScoped scoped beans. A
  warning may be issued when the injection point is not an `org.eclipse.microprofile.jwt.ClaimValue` or
  `jakarta.inject.Provider` interface."
- "MP-JWT implementations are required to generate a `jakarta.enterprise.inject.spi.DeploymentException` for a claim
  value injection into Passivation capable beans, for example, @SessionScoped."
- "MP JWT implementations may issue a warning for any other context with a lifetime greater than @RequestScoped."

### Fix

The extension follows the claims to the beans that hold them (`ClaimHolders`):

- **`@SessionScoped`, or another passivating scope**: the deployment is refused, for every form of claim, `ClaimValue`
  included, but the lookups `Instance<T>` and `Provider<T>`, which the specification allows there.
- **`@ApplicationScoped`, `@Singleton`, any other scope than `@RequestScoped` and `@Dependent`, a REST `@Provider`**:
  the application starts, as the specification requires, and one `WARNING` per start (`ClaimScopeWarning`, a `Startup`
  observer, so a packaged application logs it too) names each claim read once: field, constructor or initializer
  parameter, producer parameter, `Optional<T>` included, in the bean itself, in a `@Dependent` bean injected in it or
  in an interceptor of it. `ClaimValue<T>`, `Supplier<T>`, `Provider<T>` and `Instance<T>` read the claim at each call.

A build that finds a claim to refuse prints it and freezes nothing (Vauban's rule for an extension that reports an
error); the start refuses the deployment.

**Fixed in Vauban since, by its BUG-20261205-73**: a packaged application logged the warning twice. The annotation
processor and `vidocq:generate` each record the synthetic observer (`vauban-synthetic-metadata.properties`, `vauban-frozen-synthetic.properties`), and the
start collapses identical synthetic beans (`SyntheticComponentRegistrar.syntheticSignature`), not identical observers.
Any synthetic observer of an extension runs twice there, the start check of Ravel included.

---

## BUG-20261205-56 — A refused token leaves no trace

- **Opening date**: 2026-12-05
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

A token the validator refuses gave a bare 401: no line in the log, at any level, and no `WWW-Authenticate` header. The
401 and 403 of `@RolesAllowed` had no header either. Without a verification key (`mp.jwt.verify.publickey` and
`.location` both unset) the tokens were ignored and every caller was anonymous, without a word.

### Minimal repro

`JwtAuthenticationFilterTest` (`refusedToken_*`, `invalidBearer_abortsWith401`, `tokenWithoutAVerificationKey_*`) and
`RolesAllowedEnforcementTest` ("the challenge of a refusal").

### Cause

`JwtAuthenticationFilter` dropped the `JwtValidationException`, whose message says why, and built the response without
a header. RFC 6750, section 3: the resource server "MUST include the HTTP `WWW-Authenticate` response header field".

### Fix

- **Header** (`BearerChallenge`): `Bearer realm="MP-JWT", error="invalid_token"` for a refused token; no error code for
  a caller without one; `error="insufficient_scope"` on the 403 of a token without the role. `@DenyAll`, and a caller
  another mechanism authenticated, get a 403 without it. No `error_description`: the reason stays on the server.
- **Log**: one `DEBUG` line per refusal, logger `io.vidocq.cervantes.jaxrs.JwtAuthenticationFilter`: `Bearer token
  refused: token has expired`. Anyone who reaches the server can have tokens refused, and an expired one is ordinary: a
  level that is on by default would let the clients decide the size of the log. The line holds neither the token nor a
  claim value, is cut at 200 characters and has no control character (a token's `kid` or `alg` is the client's text).
  The message of `mp.jwt.verify.token.age` no longer gives the age, which tells `iat`.
- **No key**: one `WARNING` per start, at the first token ignored.

---

## BUG-20261205-61 — A malformed encrypted token answers 500

- **Opening date**: 2026-12-05
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

With a decryption key configured (`mp.jwt.decrypt.key.location`), a bearer token of five parts whose encrypted key,
initialization vector, ciphertext or tag is no base64url answers 500 and logs a stack trace at `ERROR`, where a refused
token is a 401. So does a well-formed one whose content key is empty. No secret is needed to write either: the
encryption key is public.

Two more shapes were decrypted although the header says `A256GCM`: a content key of 128 or 192 bits, an initialization
vector or a tag of another length than its own. The signature of the nested token was still checked.

### Minimal repro

`curl -H 'Authorization: Bearer <header>.*.AAAA.AAAA.AAAA'` on a packaged application, `<header>` being the base64url of
`{"alg":"RSA-OAEP-256","enc":"A256GCM","cty":"JWT"}`. `MalformedTokenTest`: 11 of its 29 tests failed.

### Cause

`JweDecryptor` caught `GeneralSecurityException` only. `Base64.Decoder.decode` and `new SecretKeySpec(new byte[0], …)`
throw `IllegalArgumentException`, which the authentication filter rightly does not take for a refusal. No length was
checked.

### Fix

Each part is decoded with its name in the refusal, and the lengths of RFC 7518, section 5.3, are required: content key
32 bytes, initialization vector 12, tag 16. The caller gets the 401, its `WWW-Authenticate` header and the `DEBUG` line
of BUG-20261205-56.

Checked and already refused: a header that is no JSON object or names no supported `alg` or `enc`, deeply nested JSON,
an unknown `kid`, and every malformed signed token.

---

## BUG-20261205-62 — A `@Claim` whose `value` and `standard` name two claims is accepted

- **Opening date**: 2026-12-05
- **Status**: FIXED (fix/jwt-claim-scope)

### Symptom

`@Inject @Claim(value = "exp", standard = Claims.iat) Long time` starts and injects `iat`, without a word.

### Minimal repro

`ClaimNameTest`: 6 of its 7 tests failed, no `DeploymentException` and a build that froze the application.

### Cause

`ClaimResolver.claimName` prefers `standard` over `value`, and nothing compared them. MicroProfile JWT 2.1 and 2.2,
"CDI Injection Requirements", "Injection of `JsonWebToken` claims via Raw Type, ...": "MP-JWT implementations are
required to throw a `DeploymentException` when detecting the ambiguous use of a `@Claim` qualifier that includes
inconsistent non-default values for both the value and standard elements".

### Fix

`CervantesClaimExtension` reports an error for such an injection point, with its place and both names. Where Vauban's
processor runs, the compilation fails; elsewhere the start throws the `DeploymentException`. The same name in both
members is accepted, as is either one alone.

## BUG-20261210-131 — The class-level `@RolesAllowed` of an interface is ignored

- **Opening date**: 2026-12-10
- **Status**: FIXED (fix/cervantes-class-roles)

### Symptom

`@RolesAllowed("admin") interface ReportApi { @GET @Path("/report") String report(); }`, implemented by a resource
class without a security annotation: `GET /report` answers 200 without a token.

### Minimal repro

`RolesAllowedEnforcementTest`, section "class-level annotation of an interface" (3 of its 5 tests failed),
`CervantesJwtIntegrationTest.classLevelRolesAllowedOfTheInterface_protectsItsImplementation` on the
assembled runtime: 200 where 401 was expected.

### Cause

`RolesAllowedDynamicFeature` read the method-level annotations of the interface method (BUG-20261204-13 of Cassini),
but the class-level ones of the resource class only.

### Fix

The class-level annotation of each interface or superclass whose method the method that runs implements or overrides
counts, when that method carries none, together with the other annotations that apply (see BUG-20261210-133).

## BUG-20261210-132 — The class-level `@RolesAllowed` of the superclass that declares an inherited method is ignored

- **Opening date**: 2026-12-10
- **Status**: FIXED (fix/cervantes-class-roles)

### Symptom

`@RolesAllowed("admin") abstract class AdminBase { @GET @Path("/legacy") public String legacy() {...} }` and
`@Path("/sub") class AdminSubResource extends AdminBase {}`: `GET /sub/legacy` answers 200 without a token. With a
class-level `@RolesAllowed("other")` on the subclass, `other` was required instead of `admin`.

### Minimal repro

`RolesAllowedEnforcementTest`, section "class-level annotation of the superclass that declares the method" (5 of its
7 tests failed), `CervantesJwtIntegrationTest.classLevelRolesAllowedOfTheSuperclass_protectsTheMethodASubclassInherits`.

### Cause

The class-level annotation was read on `ResourceInfo.getResourceClass()` only. Jakarta Annotations 2.1, "Inheritance
of class-level annotations": a class-level `@RolesAllowed`, `@PermitAll` or `@DenyAll` applies to the methods the class
declares, the ones a subclass inherits included.

### Fix

The class-level annotation of the class that declares the method that runs counts first. The one of the resource class
counts too, which Jakarta Annotations does not ask: a method inherited from an unannotated superclass keeps the
constraint of the resource class, as before and as JAX-RS implementations do. Where both carry a `@RolesAllowed`, the
caller needs a role of each: never looser than Jakarta Annotations, nor than before. An override without an annotation
keeps the class-level annotation of the superclass that declares the overridden method.

## BUG-20261210-133 — An inherited `@PermitAll` lifts the class-level `@RolesAllowed` of the resource class

- **Opening date**: 2026-12-10
- **Status**: FIXED (fix/cervantes-class-roles)

### Symptom

`interface StatusApi { @GET @Path("/status") @PermitAll String status(); }` implemented by
`@RolesAllowed("user") class UserStatusResource`: `GET /status` answers 200 without a token. An inherited
`@RolesAllowed` lifted a class-level `@DenyAll` the same way.

### Minimal repro

`RolesAllowedEnforcementTest`, section "an inherited method-level annotation never loosens a class-level one" (3 of
its 8 tests failed),
`CervantesJwtIntegrationTest.permitAllOfTheInterfaceMethod_doesNotLiftTheClassLevelRolesAllowedOfTheImplementation`.

### Cause

The first annotation found on the method or on a method it implements or overrides counted as the method level, and
beat any class-level annotation. Jakarta Annotations says nothing of an annotation on an interface method, which Java
does not inherit; Jakarta REST 4.0 §3.6 lets the JAX-RS annotations live there, not the security ones.

### Fix

Decided, failing closed: the annotation on the method that runs still wins over every class-level one. Without one,
the annotations of the interface or superclass methods it implements or overrides (else the class-level one of that
type), the class-level one of the class that declares it and the one of the resource class all apply: a `@DenyAll`
among them refuses everyone, the caller needs a role of each `@RolesAllowed` among them, and a `@PermitAll` lifts none.
One `RolesAllowedRequestFilter` checks every set of roles, as JAX-RS ignores a second registration of the same filter
class. Documented in `usage.adoc#annotation-precedence`; where two sets of roles apply, a caller with the resource
class's role alone, let in before, now gets a 403 (`migration.adoc#upgrading-from-0-5-0`).

## BUG-20261210-134 — A role named twice in `@RolesAllowed` opens the method to everyone

- **Opening date**: 2026-12-10
- **Status**: FIXED (fix/cervantes-class-roles)

### Symptom

`@RolesAllowed({"admin", "admin"})`: the method answers 200 without a token.

### Minimal repro

`RolesAllowedEnforcementTest.aRoleNamedTwice_isRequiredOnce` (an `IllegalArgumentException` out of `configure`),
`CervantesJwtIntegrationTest.aRoleNamedTwice_isStillRequired` on the assembled runtime: 200 where 401 was expected.

### Cause

`Set.of(roles.value())` throws on a duplicate element, and Cassini's `FilterRegistry.configure` catches a
`RuntimeException` of a dynamic feature and binds nothing (BUG-20261210-135).

### Fix

`Set.copyOf(Arrays.asList(roles.value()))`.

## BUG-20261210-135 — A method whose security annotations cannot be read is left open

- **Opening date**: 2026-12-10
- **Status**: FIXED in Cervantes (fix/cervantes-class-roles); the cause in Cassini stays OPEN

### Symptom

Any exception thrown while `RolesAllowedDynamicFeature` reads a method's annotations (BUG-20261210-134, a
`TypeNotPresentException` from an annotation that names a missing class) leaves the method without a filter: open.

### Minimal repro

`RolesAllowedEnforcementTest.aMethodWhoseAnnotationsCannotBeRead_isRefusedToEveryone` and
`aMethodWhoseClassesCannotBeLinked_isRefusedToEveryone`: the exception or error came out of `configure`. On Cassini,
`FilterRegistry.configure` catches a `RuntimeException` ("a failing feature registers nothing").

### Cause

Cassini fails open on a failing dynamic feature. Cervantes is the feature that decides who may call the method.

### Fix

`RolesAllowedDynamicFeature.configure` catches a `RuntimeException` or a `LinkageError` (a `NoClassDefFoundError` out
of `getDeclaredMethod`), logs it at `ERROR` and registers the `@DenyAll` filter. Open: Cassini still binds nothing for
any other dynamic feature that fails, a security one among them.

## BUG-20261211-42 — The security annotations of a generic declaration miss its typed implementation

- **Opening date**: 2026-12-11
- **Status**: FIXED (fix/cervantes-peano-side)

### Symptom

`interface Repository<T> { @DenyAll void create(T item); }` implemented by
`class StringRepository implements Repository<String> { public void create(String item) { } }`: when the JAX-RS
runtime hands `RolesAllowedDynamicFeature` the typed implementation `create(String)`, the `@DenyAll` of the interface,
and its class-level annotation, do not apply, and the method is open. Cassini hands over the interface method or the
bridge, so it was not exposed there; another JAX-RS runtime may hand over the implementation.

### Minimal repro

`RolesAllowedGenericDeclarationsTest`, with no JAX-RS runtime: 7 of its 10 tests failed (`NONE` where `DENY_ALL` or
`ROLES_ALLOWED` was expected).

### Cause

The declarations of each supertype were looked up with `getDeclaredMethod(name, parameterTypes)`: the erased
declaration takes `Object`, the implementation `String`.

### Fix

`OverriddenDeclarations`: when no declaration has the exact parameter types, a declaration of the same name and arity
matches when its generic parameter types, once the type arguments the resource class gives its type are in (followed
through every superclass and interface), are the parameter types of the method. A match only adds constraints, so
the result is never looser than before. A generic signature that cannot be read: BUG-20261211-46.

## BUG-20261211-41 — A supertype with a method that names a missing class refuses the routes of its subclasses

- **Opening date**: 2026-12-11
- **Status**: FIXED (fix/cervantes-peano-side)

### Symptom

A class between the resource class and the class that declares a resource method, or a superclass the resource method
overrides, declares a method whose signature names a class missing at run time (a method for an optional dependency
left out): every route of the resource class answers 403 to everyone, with an `ERROR` log. Cervantes 0.5.0 served
them.

### Minimal repro

`RolesAllowedEnforcementTest.anUnlinkableIntermediateClass_doesNotRefuseTheRoute` and
`theDeclarationsOfAnUnlinkableSuperclass_stillApply`: the fixtures of `UnlinkableHierarchy` are loaded by a class loader
that refuses `UnlinkableHierarchy.Missing`; 403 where 200 was expected.

### Cause

Since BUG-20261210-133 the feature calls `getDeclaredMethod` on every supertype between the resource class and the
declaring class. `getDeclaredMethod` links every method the class declares, and a parameter or return type that cannot
be loaded makes it throw a `NoClassDefFoundError`, whatever the method asked for. BUG-20261210-135 refuses a method
whose annotations cannot be read.

### Fix

`OverriddenDeclarations` catches the `LinkageError` of that one type, and `ClassFileDeclarations` reads its class file
with the Class-File API, without loading any class: the declarations with the name and parameter descriptors of the
resource method, or generic ones of the same name and arity, and their `@DenyAll`, `@RolesAllowed` or `@PermitAll`;
the class-level annotation of the type applies to one without. Nothing is looser than the annotations say: a generic
declaration matches when its erased parameter types take those of the method, without its type arguments being
followed, which can only add a constraint (BUG-20261211-46). Where the class file
cannot be read either (a native image, a class generated at run time), the method is refused to everyone, as before
(`anUnlinkableIntermediateClassWithoutItsClassFile_refusesTheRoute`).

## BUG-20261211-43 — A malformed security annotation stops the start instead of refusing the method

- **Opening date**: 2026-12-11
- **Status**: FIXED in Cervantes (fix/cervantes-peano-side); Cassini still lets an `Error` of any dynamic feature out

### Symptom

A security annotation the JVM cannot parse (a class file compiled against another version of the annotation, for
instance) throws an `AnnotationFormatError` out of `RolesAllowedDynamicFeature.configure`: it is an `Error`, not a
`LinkageError`, so neither the feature nor Cassini's `FilterRegistry.configure` catches it, and the application does not
start.

### Minimal repro

`RolesAllowedEnforcementTest.aMethodWhoseAnnotationsAreMalformed_isRefusedToEveryone`: the `AnnotationFormatError` came
out of `configure`.

### Cause

`configure` caught `RuntimeException | LinkageError` only.

### Fix

`configure`, and the description of the method in its log, also catch `AnnotationFormatError`: the method gets the
`@DenyAll` filter and one `ERROR` log, as for any other annotation that cannot be read (BUG-20261210-135).

## BUG-20261211-46 — An unreadable generic signature puts the annotation of a declaration on its overloads

- **Opening date**: 2026-12-11
- **Status**: FIXED (fix/cervantes-peano-side)

### Symptom

A generic signature that names a class missing at run time cannot be read. A superclass declares
`@RolesAllowed("admin") void find(List<Missing> items)` and the resource class an overload `find(Set<String> items)`:
the overload required `admin`, where 0.5.0 left it open. A resource class that implements `Listener<Missing>` lost the
type arguments of every supertype: `find(Integer)`, an overload of `find(T)` of `Base<String>`, required `admin` too.
Read from the class file of an unlinkable supertype (BUG-20261211-41), a generic declaration matched every method of
its name and arity.

A first fix matched a declaration whose generic signature could not be read when each of its erased parameter types
was assignable from the parameter of the method, and left unknown only the type arguments of an interface that could
not be read. Reflection reads the generic interfaces of a class all at once, so one of them still hid the others; and
an erasure of `Object` or `Collection` takes an overload: `find(Integer)` next to `find(T)` of a `Base<Missing>`, and
`find(List)` or `find(Set)` next to `find(Collection<Missing>)`, still required `admin`.

### Minimal repro

`RolesAllowedEnforcementTest.anUnreadableGenericDeclaration_doesNotReachAnOverloadItCannotBe`,
`anUnreadableGenericInterface_keepsTheTypeArgumentsOfTheSuperclass` and
`aGenericDeclarationOfAnUnlinkableSuperclass_doesNotReachAnOverload`: a 403 filter where none was expected. With
top-level resource classes, as an application has them: `UnreadableGenericSignaturesTest` (`SignatureFixtures`).

### Cause

`OverriddenDeclarations` counted a candidate whose generic parameter types could not be read as a match, by name and
arity, and read the generic supertypes of a class in one call: one unreadable interface made it throw for every
candidate. `ClassFileDeclarations` matched a generic declaration by name and arity.

### Fix

When reflection cannot read a generic signature, `ClassFileDeclarations.Signatures` reads the generic signatures of the
class files of the resource class and its supertypes, which name each class without loading it, every supertype on its
own. A declaration matches when, once the type arguments are in, each of its parameters has the erasure of the
parameter of the method, as an override does: a parameter of a class missing at run time never has the erasure of the
parameter of a method that loaded; a parameterized one has its own erasure, `List` for `List<Missing>`; a type
variable nothing gives an argument has the erasure javac wrote. The overrides keep their constraint
(`UnreadableGenericSignaturesTest`). `ClassFileDeclarations` applies the same rule to an unlinkable supertype. Only
without class files (a native image, a class generated at run time) does a declaration match when its erased parameter
types are assignable from those of the method, which can only add a constraint
(`withoutClassFiles_theOverridesKeepTheirConstraint`). For a declaration read from a class file, assignability is
decided from the descriptors of the parameter type of the method and of its supertypes, which are loaded already: no
class is loaded by a name read from a class file, and a class missing at run time takes nothing
(`ClassFileDeclarationsTest`).

## BUG-20261212-03 — The class-file fallback loses the annotation of a typed override and of a bounded type variable

- **Opening date**: 2026-12-12
- **Status**: FIXED (fix/cervantes-classfile-bridge)

### Symptom

When the methods of a supertype cannot all be linked (a method names a class missing at run time), the security
annotations of its declarations are read from its class file (BUG-20261211-41). Two cases lost them, and the method was
served open where the annotation required roles or denied it:

- a resource method that is the erased generic declaration, `Api.create(Object)`, implemented by an unlinkable class
  with a typed override `@DenyAll create(String)`: the override, and the class-level annotation applied through it,
  were not reached;
- an unlinkable `Repo<T>` with `@DenyAll create(T)`, extended by `Impl<X extends Number> extends Repo<X>`: the
  declaration was compared as `create(Object)` with `Impl.create(Number)`, judged not overridden, and dropped.

### Minimal repro

`BridgeDeclarationsTest` (`BridgeFixtures`): `aTypedOverride_isReachedFromTheErasedDeclaration`,
`theClassLevelAnnotationOfATypedOverride_isReachedFromTheErasedDeclaration`,
`aBoundedTypeVariableHandedOn_takesTheErasureOfItsBound`,
`aTypeVariableBoundedByAnother_takesTheErasureOfTheFirstBoundOfEach`,
`aTypeVariableBoundedByOneOfTheEnclosingClass_isNotTakenForObject`, `theRolesOfTheBridgeAndOfItsTarget_bothApply`, the bridge as resource method
(`theBridgeOfABoundedOverride_reachesTheDeclarationItOverridesAtTheJvmLevel`), a bridge stripped of its annotations
(`aBridgeWithoutAnnotations_*`), array, intersection and enclosing-class type variables: a `NONE` constraint where
`@DenyAll` or `@RolesAllowed` applies.

### Cause

`ClassFileDeclarations` skipped every bridge method and compared a typed override only with the parameter types of the
resource method, which are the erased ones. `Signatures` gave no erasure to a type variable of the subtype handed on to
the supertype (the reflection path falls back to its first bound), so the supertype variable kept the erasure javac
wrote for the supertype itself.

### Fix

A bridge method is matched by its own (erased) descriptor and resolved to the method it calls, whose annotations apply
(both together when the compiler copied them). A declaration whose erased descriptor is exactly the parameters of the
resource method (the bridge itself) overrides it at the JVM level, as `OverriddenDeclarations` decides. A type variable of a class that nothing gives an argument has
the erasure of its first bound, followed through variables, `Object` without a bound; a type variable of the method
itself keeps the descriptor, and one no class of the hierarchy declares (of an enclosing class), or whose bound is
one (`X extends T`, `T` of the enclosing class), is unknown: its
parameter may take any class its descriptor does. A raw extension still gives no argument: the declaration is
overloaded, not overridden (`aRawExtension_doesNotReachAnOverload`).
