# MicroProfile TCKs on the assembled Vidocq runtime

This directory hosts the official MicroProfile TCK runners (`vidocq-runtime-tck-*`).
Unlike the per-brick TCK runners that live in each implementation repository
(knock-tck, dirac-tck, …) and certify one implementation in isolation, these runners
certify **the assembled Vidocq runtime**: the exact boot path a real application uses.

Status: **1888 official TCK tests green** (full re-run 2026-10-04, see the results below), all 8
runners on the embedded Vidocq container, with one documented exclusion: the `ee-security-optional`
TestNG group of the JWT suite.

## How the TCKs run

All runners share the same Arquillian harness,
[`vidocq-runtime-arquillian`](vidocq-runtime-arquillian/):

1. **Materialization** — each ShrinkWrap archive the TCK produces is exploded to disk
   (`MaterializedDeployment`): classes, `WEB-INF/lib` jars (bean archives per the CDI
   spec — their classes and `microprofile-config.properties` are honored),
   `META-INF/services` files. A dedicated `URLClassLoader` is created per deployment
   and installed as the thread context class loader.
2. **Real boot** — `VidocqEmbeddedContainer` boots `VidocqBootstrap` exactly like a
   production application: extensions are discovered through the `ServiceLoader` SPI
   (`VidocqExtension`), lifecycle `configure → beforeStart → onStart → onStop`. The
   runtime under test is **not modified or bypassed** — each runner only declares the
   extension(s) an application would declare (e.g. `vidocq-runtime-knock-health-extension`).
3. **BCE discovery** — `BuildCompatibleExtension` service files found in the deployment
   are prepended to the bean class names so Vauban runs their **full** lifecycle
   (`@Discovery → @Synthesis`), not just the `@Enhancement` replay that plain
   `ServiceLoader` registration would give.
4. **Test enrichment** — `VidocqCdiTestEnricher` injects TCK test instances (fields and
   method parameters) from the running Vauban container, and recycles the CDI request
   context around each test.
5. **In-JVM protocol** — the Arquillian `Local` protocol: tests execute in the same JVM
   as the booted runtime; HTTP-facing TCKs hit the real Chappe server on pinned ports.

### Running them

The runners are gated behind the `tck` Maven profile — a normal `mvn install`
neither downloads nor runs anything TCK-related.

```bash
# from the vidocq repo root, after ./mvnw install -DskipTests
./mvnw -Ptck -pl vidocq-runtime-integration-tests/vidocq-runtime-tck-knock-health test
# or all runners:
./mvnw -Ptck -pl vidocq-runtime-integration-tests -amd test
```

## Results (2026-10-04 — full re-run on the assembled runtime; OpenAPI, JWT and Telemetry re-run on the MicroProfile 7.2 finals on 2026-12-01)

| Runner | Spec | Tests | Container |
|---|---|---:|---|
| `vidocq-runtime-tck-knock-health` | Health 4.0 | 28 | Vidocq embedded |
| `vidocq-runtime-tck-dirac-metrics` | Metrics 5.1 (not in the 7.2 platform) | 127 | Vidocq embedded |
| `vidocq-runtime-tck-cyrano-restclient` | Rest Client 4.0 | 235 | Vidocq embedded |
| `vidocq-runtime-tck-heisenberg-faulttolerance` | Fault Tolerance 4.1 | 463 | Vidocq embedded |
| `vidocq-runtime-tck-grimm-openapi` | OpenAPI 4.2 (TCK 4.2) | 364 | Vidocq embedded |
| `vidocq-runtime-tck-cervantes-jwt` | JWT Auth 2.2 (TCK 2.2.1) | 208 | Vidocq embedded |
| `vidocq-runtime-tck-humboldt-telemetry` | Telemetry 2.2 (TCK 2.2) | 85 | Vidocq embedded |
| `vidocq-runtime-tck-ravel-config` | Config 3.1 | 378 | Vidocq embedded |
| **Total** | | **1888** | |

MicroProfile 7.2 was published on Maven Central on 2026-11-30. On 2026-12-01 the OpenAPI, JWT and Telemetry
runners moved from the release candidates to the versions the platform names (OpenAPI 4.2-RC5 to 4.2, Telemetry
2.2-RC3 to 2.2, JWT 2.2 to 2.2.1) and ran again with the same counts: the final TCK jars hold the same classes as the
release candidates (only their license files changed), and JWT 2.2.1 changes one test, `RsaAndEcSignatureAlgorithmTest`,
which now packages its JWK Set in the deployment. The five other runners keep their 2026-10-04 counts, unchanged in the
TCK nightly of 2026-11-30. This is not a certification claim. Compared with the 2026-08-27 run: JWT +2
(`RsaAndEcSignatureAlgorithmTest`), OpenAPI +18 (346 to 364, the same delta as grimm's own
harness, whose 367 additionally counts 3 grimm-local tests: `GrimmTckSmokeTest` and
`DotNameCompatibilityTest`), Telemetry unchanged, the five other runners unchanged.

### 2026-08-27 audit — two counting errors corrected

- **Config: 349 was 349 out of 378.** Both the ravel harness and this runner
  restricted surefire to `**/*Test.class`, `**/*Tests.class`, `**/*IT.class`, which
  silently skipped `emptyvalue.EmptyValuesTestProgrammaticLookup` (28 tests) and
  `profile.TestCustomConfigProfile` (1 test). Running them exposed a real defect —
  separator-only values (`","`, `",,"`) were not treated as missing for array/list
  lookups (ravel `BUG-20260827-01`, fixed). Both include lists now name the two
  classes explicitly; the suite is 378/378, the same count WildFly 38 certifies.
- **OpenAPI: the runner pinned TCK 4.0.2** (with a comment wrongly stating "MP 7.1
  pins OpenAPI 4.0"); MicroProfile 7.1 pins OpenAPI 4.1. Bumped to 4.1.1: 346/346
  (WildFly 38: 346).

Reference counts used for the audit come from WildFly 38.0.0.Final's MicroProfile 7.1
certification (`wildfly/certifications`, branch `MP7.1`): Config 378, Fault Tolerance
439 (4.1.2), Health 28, JWT 192, OpenAPI 346, Rest Client 235, Telemetry 77. Where
Vidocq runs more tests (FT 463, JWT 206, Telemetry 85) it is because WildFly excludes
optional groups Vidocq keeps.

Seven of the eight suites run with **zero test exclusions**. Notably, the OpenAPI
suite previously passed 307 tests with 2 excluded classes under the old ad hoc
harness (the assembled runtime passed the full 344 of the 4.0.2 suite at the time; 346 with 4.1.1, 364 with the 4.2 suite), and the Rest Client suite ran
without its `ssl/**`/`sse/**` packages until 2026-07-13 — Cyrano now implements the
SSL options and SSE Publisher return types, and the full 235-test suite passes (the
9 TestNG skips are the Reactive Streams `PublisherVerification` harness's own
`untested_*`/optional self-skips, not exclusions). One runner keeps a documented,
deliberate exclusion:

- **JWT** — the `ee-security-optional` TestNG group is excluded: Jakarta EE
  full-profile integration outside the MicroProfile runtime scope, per the MP JWT
  TCK's own documentation. The `ejb`/`jacc`/`servlet` packages that earlier runs
  excluded no longer exist in the JWT 2.2 tests jar, so there is no package exclusion
  any more.

(Bookkeeping note: earlier revisions of this file stated a 1780 total — an
addition error; the per-runner numbers were correct and summed to 1770.)

## Jakarta EE Core Profile 11

Beyond MicroProfile, Vidocq targets **Jakarta EE Core Profile 11** certification.
That is a two-tier exercise (see `CERTIFICATION.md` at the repo root for the full
process): the profile-level composite TCK, plus the standalone TCK of each of the
seven constituent specifications. Develop against Maven Central; the certifying run
uses the EFTL-signed binaries.

**Constituent spec TCKs — all green:**

| Spec | Runner | Result |
|------|--------|--------|
| Annotations 3.0 (signature) | `vidocq-runtime-tck-annotations` | 1/1 (JDK 25) |
| CDI 4.1 Lite (+ Interceptors 2.2) | `vauban/vauban-tck-runner` | 774/774 |
| Dependency Injection 2.0 (atinject) | `vauban/vauban-atinject-tck-runner` | pass (EFTL TCK 2.0.2 via `-Datinject.tck.version=2.0.2`; pom defaults to 2.0.1, the latest on Central) |
| JSON Processing 2.1 | `champollion/champollion-tck` | 179/179 api + 18/18 pluggability (TCK 2.1.1 EFTL, 0 fail) |
| JSON Binding 3.0 | `champollion/champollion-tck` | 295 run, 0 fail, 5 skipped |
| RESTful Web Services 4.0 | `cassini/cassini-tck` | 2670 run, 0 fail, 131 skipped |

**Profile composite TCK** — `vidocq-runtime-tck-coreprofile` runs the
`jakarta.tck.coreprofile:core-profile-tck-impl` composite tests on the assembled
runtime (Cassini + Champollion + Vauban over real HTTP). **13/13** on JDK 25 with
the corrected TCK **11.0.1** (2026-12-10: 13 run, 0 failures, 0 errors, 0 skipped).

11.0.1 is not on Maven Central: install it first, into the local repository the
build uses (`TCK_LOCAL_REPOSITORY`, default `~/.m2/repository`; the script checks
the bundle's SHA-256):

```bash
TCK_LOCAL_REPOSITORY=<repository> \
  vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-tck-coreprofile/install-tck.sh
./mvnw -B -ntp -Dgib.disable=true -Ptck -am verify \
  -pl vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-tck-coreprofile
```

The TCK nightly runs it in `tck / RUNTIME`, after the prepare step has run
`install-tck.sh` into the runner's `~/.m2/repository`.

With TCK 11.0.0 (on Maven Central, used for the 0.3.0 certifying run) it was
**10/13**: 3 tests failed on a JDK 25 vs TCK-helper incompatibility —
`Utils.getDescriptor()` needs `RETAIN_CLASS_REFERENCE` on JDK 25 (a documented
contract JDK ≤ 21 enforced leniently). Not a Vidocq defect; challenge **filed and
accepted** as
[`jakartaee/platform-tck#2730`](https://github.com/jakartaee/platform-tck/issues/2730)
(`CERTIFICATION.md` §6), and fixed in 11.0.1.

The former Cassini gaps are closed: the JAX-RS client now serialises/deserialises
POJO entities through JSON-B (honouring a `ContextResolver<Jsonb>`) and emits a
single comma-separated `Accept` header — Jakarta REST 4.0 TCK stays at 0 failures.

## Jakarta Servlet 6.1 (Foy, as the runtime assembles it)

`vidocq-runtime-tck-foy-servlet` runs the official Jakarta Servlet 6.1 TCK
(`jakarta.tck:servlet-tck-runtime:6.1.0`) on the assembled runtime: each test WAR boots
`VidocqBootstrap`, and the Servlet extension deploys it through `FoyChappeBoot`, with Vauban, on
the shared Chappe listener under `/<war name>` (`servletContextPerArchive` of the embedded
container). Foy's own `foy-tck` certifies the brick alone, driving Foy's internals without CDI;
this runner certifies the assembly a real application gets.

The TCK is **not on Maven Central**: Foy's `install-tck.sh` downloads the Eclipse bundle, checks its SHA-256 and
installs `servlet-tck-runtime`, `servlet-tck-util` and the `servlet-tck` parent pom (`foy/foy-tck/README.md`). Point
`TCK_LOCAL_REPOSITORY` at the local repository the build below uses. The runner is not in the pull-request list; the
TCK nightly runs it in `tck / RUNTIME`, after a prepare step that runs `install-tck.sh` into the runner's
`~/.m2/repository` before the install (BUG-20261123-65).

**Excluded tests (three lines)**, in `vidocq-runtime-tck-foy-servlet/tck-excludes.txt` (surefire `excludesFile`: it takes a
method filter, which `<excludes>` refuses). Foy's own `foy-tck` runs and passes them; they come back once the runtime
closes the gap. The two CLIENT-CERT classes were excluded too, until the runtime served https (Vidocq/vidocq#872):

| Test | Reason | Removed by |
|------|--------|------------|
| ~~`spec.security.clientcert.ClientCertTests`~~ | CLIENT-CERT over https: the runtime had no TLS listener | removed by Vidocq/vidocq#872: pass |
| ~~`spec.security.clientcertanno.ClientCertAnnoTests`~~ | same | removed by Vidocq/vidocq#872: pass |
| `api.jakarta_servlet_http.httpsessionx.HttpSessionxTests.expireHttpSessionxTest` | the test drives `/servlet_jsh_httpsessionx_web` and `/servlet_jsh_httpsessionx2_web` on one host and port; the runtime serves one Servlet application per boot (`FoyMountHandlerProvider` refuses a second), each on its own port (details below) | Vidocq/vidocq#874 (several boots behind one listener) |
| `getRequestedSessionIdTest1` and `getRequestedSessionIdTest2` of `HttpRequestClient`, in every request test class | the session id comes as a `;jsessionid=` path parameter in a war that names no `<tracking-mode>`; Foy tracks sessions by cookie alone unless the application asks for `URL` (BUG-20261221-44 in `foy/BUG.md`). `foy-tck` gives such a war `COOKIE` and `URL` and runs them; the runtime deploys the war as it is | a way for the runner to give a war its tracking modes |

**Why `expireHttpSessionxTest` fails on the runtime (checked 2026-11-29 against the 2026-11-28 run without the
exclusion):** it is a routing failure, not a session one. `HttpSessionxTests` deploys two WARs. The test asks
`/servlet_jsh_httpsessionx_web/TestServlet` for a session (`getNewSession`, `setMaxInactiveIntervalTest`), waits 11 s, then sends
`GET /servlet_jsh_httpsessionx2_web/expireHttpSession` to **the same host and port**. The embedded container boots one
runtime per WAR, each with its own Chappe listener on its own free port (in that run `127.0.0.1:44535` for the first
WAR, `127.0.0.1:41493` for the second): the second request reaches the first WAR's listener, where nothing is mounted
under `/servlet_jsh_httpsessionx2_web`, and Chappe answers 404. The TCK reports
`Unexpected 404 received from target server! Request path: /servlet_jsh_httpsessionx2_web/expireHttpSession`, then
`[BaseUrlClient] setMaxInactiveIntervalTest failed!` (the name of the last `apitest` the client was given) after
11.01 s. The servlet of the second WAR never runs: session expiry, the session configuration and the scavenger of the
runtime are not involved. The 7 other tests of the class pass: 3 stay in the first WAR, and 4 reach the second from
the first one's servlet, through `ServletContext.getContext("/servlet_jsh_httpsessionx2_web")` (Foy's
`CrossContextRegistry` is JVM-wide), never with a request of their own. `foy-tck` passes the test because its Arquillian container mounts every WAR on one Chappe
server (`ServletTestHost`). No setting of the runtime or of the harness closes the gap today: one listener serving
several boots of one JVM is Vidocq/vidocq#874, whose last pull request removes the exclusion.

```bash
# from the monorepo root, with a scratch local repository in $REPO
TCK_LOCAL_REPOSITORY=$REPO vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/foy/install-tck.sh
./mvnw -ntp -Dmaven.repo.local=$REPO -Dmaven.repo.local.tail=$HOME/.m2/repository install -DskipTests
cd vidocq-runtime && ../mvnw -ntp -Dmaven.repo.local=$REPO -Dmaven.repo.local.tail=$HOME/.m2/repository \
  -Ptck -pl vidocq-runtime-integration-tests/vidocq-runtime-tck-foy-servlet test
```

**CLIENT-CERT (2026-11-28, Vidocq/vidocq#872, branch `feat/runtime-https` on `main` `06be1dc5e`, 14 min 38 s, without
the exclusions):** 1714 run, **1706 passing**, 1 error, 7 skipped. `ClientCertTests` and `ClientCertAnnoTests` pass:
the runtime has an HTTPS listener now, and `arquillian.xml` declares the `https` container of their
`@TargetsContainer("https")` (`https=true` on the embedded container, which boots the deployment with
`vidocq.https.port` on a free port and the runtime configuration of its `configuration` property). The listener serves
with a key store `keytool` generates at build (`target/tls/server.p12`, SAN `127.0.0.1` and `localhost`), asks for a
client certificate (`vidocq.tls.client-auth=request`) and trusts the TCK's `cts_cert`; the surefire configuration
declares its subject as a certificate user (`vidocq.servlet.users.cts.subject-dn`, role `Administrator`), and the TCK
client presents `clientcert.jks` and trusts the generated certificate (`javax.net.ssl.*`). The error was
`HttpSessionxTests.expireHttpSessionxTest`, which `tck-excludes.txt` still excludes: with it, 1713 run, 1706 passing,
0 failures, 0 errors.

**With the exclusions (2026-11-28, `main` at `06be1dc5e`, 14 min 30 s):** 1711 run, **1704 passing**, 0 failures, 0 errors, 7 skipped (the HTTP/2 push tests, as in `foy-tck`). Against `foy-tck`'s 1714 run, 1707 passing: the difference is the three excluded tests and nothing else; `HttpSessionxTests` runs its 7 other tests.

**Re-run (2026-11-28, `main` at `9564a93a5`, 14 min 33 s):** 1714 run, 1704 passing, 3 errors, 7 skipped: the
same three as below (`ClientCertTests`, `ClientCertAnnoTests`, `HttpSessionxTests.expireHttpSessionxTest`).

**Result (2026-10-19, Foy main `826672b`, Ibarra `6b68c8e`, 14 min 23 s):** 1714 run, **1704 passing**, 3 errors,
7 skipped (api 858/859, spec 198/207, pluggability 646/646, compat 2/2). The TCK's JSP pages now run:
`vidocq-runtime-arquillian` compiles a war's pages with Ibarra at deployment (`WarJspPages`) when the runner puts
`ibarra-compiler` and `ibarra-foy` on its class path, and hands the runtime their layer (`DeploymentApplicationLayer`),
where Foy finds the engine. `ServletContext40Tests` (3 → 0) and `SecFormTests` (2 → 0) improved; no other class
changed. The 2026-10-18 run was 1699: `Aordering4Tests` passes since vidocq#228 (BUG-20261018-01). The 2026-10-11 run, on Foy `8b0b81d`, was 1698; the first measure, on
Foy `ee6c899`, 1694: Foy's effective-version fix (foy#33) brought the four `getEffectiveMajor/MinorVersion` tests back.

**Response encoding (2026-10-22, Vidocq/vidocq#273):** the runtime makes UTF-8 the default response encoding of
an application that configures none, where the Servlet specification says ISO-8859-1. The TCK asserts the Servlet
default: without a setting, 20 tests fail: 9 under `api` and the same 9 under `pluggability.api`
(`getCharacterEncodingDefaultTest`, `getContentTypeTest` or `getWriterTest` of `ServletResponseTests`,
`ServletResponseWrapperTests`, `HttpServletResponseTests` and `HttpServletResponseWrapperTests`), and
`EncodingTests` `spec2Test`/`spec3Test`.
The runner sets `vidocq.servlet.response-character-encoding=ISO-8859-1`, which restores the Servlet default, in its
surefire system properties.

`foy-tck` on Foy `826672b`: 1714 run, 1707 passing, 0 errors, 7 skipped (it runs the TCK's JSP pages with
Ibarra since foy#52). Every difference is explained:

| Tests | Cause | Follow-up |
|-------|-------|-----------|
| ~~`ServletContext40Tests` JSP ×3, `SecFormTests` `test2`/`test2_anno`~~ | the runtime had no JSP engine | fixed: the Ibarra extension (vidocq#232) and the harness compiling each war's pages at deployment; pass |
| ~~`ClientCertTests`, `ClientCertAnnoTests`~~ | the runtime had no TLS listener; `foy-tck` passes them with a TLS one | fixed (Vidocq/vidocq#872): the HTTPS listener, certificate users, an `https` container; pass |
| ~~`ServletContext30Tests` `getEffectiveMajorVersion`/`MinorVersion` ×4~~ | Foy: `FoyChappeBoot` never applied the `web.xml` version; only foy-tck's harness set it | fixed in Foy (foy#33, `8b0b81d`): pass |
| `HttpSessionxTests.expireHttpSessionxTest` | the test drives two WARs on one server; the runtime serves one Servlet application per boot, so the container boots one runtime per WAR, each on its own port | excluded until Vidocq/vidocq#874 (the request to the second WAR gets a 404 from the first one's listener) |
| ~~`Aordering4Tests.absoluteOrderingTest`~~ | a `@WebListener` of a fragment that `<absolute-ordering>` excludes was registered: the harness loads the classes from the TCK jar, so their code source never named the fragment | fixed (vidocq#228, BUG-20261018-01): the Servlet extension attributes a class to the jar its class file resolves to; pass |

What the first runs found, all fixed:

- **BUG-20261011-04** (`BUG.md`): the Servlet extension stripped the context path when mounting Foy,
  which dispatches on the full path: every application under a context path other than `/` answered
  404. Fixed in Vidocq/vidocq#227.
- The embedded container served a WAR's document root nowhere: a runtime application keeps its web
  resources under `META-INF/resources/`, where the materialized deployment now copies every WAR entry
  but `META-INF` (welcome files, static pages, error pages, `getResource*`).
- Flattened to the class path root, `WEB-INF/classes/META-INF/web-fragment.xml` passed for a web
  fragment (duplicate fragment name); only `WEB-INF/lib` jars carry fragments.
- A probed free port can be taken before the runtime binds it ("Failed to bind"); a run of 207 boots
  meets it, so the container retries such a boot on another port.
- The TCK resolves `slf4j-simple` 2.0.16 offline from the local repository: the runner declares
  `slf4j-api` and `slf4j-simple` 2.0.16 so they are there.
- Multipart form fields read as parameters (`PartTests`, `Part1Tests`) failed against an older Foy
  snapshot and pass on `ee6c899`.

## Jakarta Security 4.0 (Kerckhoffs, as the runtime assembles it)

`vidocq-runtime-tck-kerckhoffs-security` runs the official Jakarta Security 4.0 TCK against Kerckhoffs as the runtime
assembles it: Foy on Chappe with Vauban, and `vidocq-runtime-kerckhoffs-security-extension` putting the application's
authentication mechanism and identity stores in service. Kerckhoffs' own `kerckhoffs-tck` measures the brick alone.

The TCK is published as sources only, so the runner is a script, not a test class:
`vidocq-runtime-tck-kerckhoffs-security/run-official-tck-security-4.0.sh [app-* ...]` downloads the distribution
(SHA-256 pinned), builds `common` and the selected `app-*` modules with the TCK's own Maven build, and runs their
Arquillian tests on the embedded Vidocq container with this module's class path. The deviations from an unmodified run
are on the command line only (the default `glassfish-ci-managed` profile off, the class path and Arquillian
configuration of this module, `sigtest.api.*`); the script header lists them. With no argument it runs the smoke set
of Kerckhoffs (`kerckhoffs-tck/BASELINE.md`). Every Maven call of the script, the install of `VIDOCQ_TCK_INSTALL=1`
included, reads and writes `vidocq-runtime/.tck-repository/` (`TCK_LOCAL_REPOSITORY` moves it), above
`~/.m2/repository`, which it only reads: a branch never replaces the published runtime snapshot there.

| Application | Result (2026-11-16) |
|---|---|
| `app-mem` | 4/4 |
| `app-mem-basic` | 4/4 |
| `app-custom` | 4/4 |
| `app-custom-session` | 5/5 |
| `app-multiple-store` | 4/4 |
| `app-multiple-store-backup` | 6/6 |
| `app-securitycontext-auth` | 5/5 |
| `app-custom-authentication-mechanism-handler` | 4/4 |
| `app-custom-authentication-mechanism-handler2` | 3/3 |
| `app-custom-rememberme` | 25/25 |
| `app-mem-policy` | 4/4 |
| `app-mem-policy2` | 5/5 |
| `app-jaxrs` | 8/8 (the REST resources are served as a servlet of Foy, `cassini-servlet`) |
| `app-mem-form` | `AppMemFormIT` 4/4; `AppMemFormImmediateIT` refused (`@LoginToContinue` expressions) |
| `app-mem-basic-decorate` | 1/2 (a CDI decorator on the mechanism) |
| `app-securitycontext` | deployment refused (an EJB) |

The default set is the thirteen first lines, 81 tests; the first seven applications give the same counts as on the
Kerckhoffs container. A local run of selected applications is a measurement, never a certification.

Scope: the Security 4.0 TCK is run **without JSF** for now. Out of scope for now: `app-mem-customform` (the only
application that uses Jakarta Faces), `AppMemFormImmediateIT` (`@LoginToContinue`), the applications that need an EJB
(`app-securitycontext*`, `app-db`), an LDAP directory (`app-ldap*`, `app-custom-identity-store-handler`) or an OpenID
provider (`app-openid*`). Still to do: the mechanism decorator (`app-mem-basic-decorate`: Vauban applies no `@Decorator`, it waits for CDI Full). The reasons, application by application, are on the `tck` page of
Kerckhoffs.

Two defects in the assembly showed up while building this runner, both fixed where they live: Vauban's bean discovery
threw `NoClassDefFoundError` on a library class whose constructor names an optional dependency (`nimbus-jose-jwt` in
the TCK wars, Vidocq/vauban#312), and Foy's web extension left a servlet without a scope, so without a bean, when it
carried a Jakarta Security annotation the model could not resolve (Vidocq/foy#111). The Security extension also lists
its services in `META-INF/services`, which a class path deployment such as this one reads instead of
`module-info.java`.

## TCK glue vs. runtime code

Each runner ships only the glue the TCK's own porting SPI requires — never patches to
the runtime:

| Runner | Glue | Why |
|---|---|---|
| cyrano | WireMock Arquillian listener | The Rest Client TCK mandates a WireMock endpoint |
| heisenberg | `FtMetricsRegistryProxyProducer`, `FtTckArchiveProcessor` | The FT TCK's `MetricGetter` resolves its own `MetricRegistryProxy` type via CDI; OTel state reset between deployments |
| cervantes | `JwtTckArchiveProcessor`, `mp.jwt.tck.jwks.baseURL` | Rewrites the TCK's hardcoded `http://localhost:8080/` to the pinned test port |
| grimm | pinned port + `test.url` | The OpenAPI TCK reads the server URL from system properties |
| humboldt | `HumboldtTckExecutor` | Required by the Telemetry TCK porting SPI (`telemetry.tck.executor`) |

The Telemetry runner deserves a note: the TCK's in-memory exporters/samplers/propagators
are OTel SDK autoconfigure SPI providers shipped inside each deployment. Humboldt's
`humboldt-otel-interop` module discovers them on the deployment class loader at boot —
a real interop feature of the runtime, not TCK wiring.

## Fixes the migration surfaced

Running the suites through the real boot path (instead of ad hoc harnesses) exposed
genuine bugs across the ecosystem, all fixed and merged (2026-07-13):

- **vauban** — synthetic beans registered twice by a BCE replay are now deduplicated;
  BCE `@Enhancement` failures carry their typed causes into the `DeploymentException`;
  `DotName` handles array/primitive descriptors.
- **knock** — a `HealthCheck` bean without a probe qualifier is silently ignored per
  spec §4.2 instead of failing deployment (fixed upstream by knock#10).
- **dirac** — the `MetricRegistry` producer is explicitly `@Default` alongside its
  `@RegistryScope` qualifier; lazy `Gauge<T>` producer for injected gauges.
- **heisenberg** — the BCE is registered via `META-INF/services`; FT validation is
  deferred when a class is not loadable (APT context).
- **grimm** — the OpenAPI model scans **all** application classes (spec §4.4), resets
  per boot, and reads static documents TCCL-first.
- **cassini** — a concrete `Application` subclass without an explicit scope defaults
  to `@ApplicationScoped` (JAX-RS §2.3.2 singleton semantics).
- **humboldt** — new `humboldt-otel-interop` module (OTel autoconfigure SPI bridge);
  the JAX-RS tracing filters are CDI-discoverable (`@Dependent` + Vauban APT provider).
- **vidocq** — `CassiniExtension` honors `@ApplicationPath` when
  `vidocq.rest.context-path` is left at its default.

The Config runner was the last to migrate (it initially stayed on Weld SE with
16 failures in 4 families, tracked as **BUG-20260713-01** in `ravel/BUG.md` —
now FIXED). That migration surfaced a second wave of fixes:

- **vauban** — synthetic beans registered with runtime array classes
  (`Boolean[].class`) resolve against `ArrayType` injection points;
  the build-time composite discovery loader exposes `getResources` of every
  source loader **and** of the caller-installed TCCL (deployment
  `microprofile-config.properties` / ServiceLoader `ConfigSource`s were
  invisible during BCE validation); `CDI.current().select(type, qualifiers…)`
  no longer drops its qualifiers and programmatic lookups expose a synthetic
  `InjectionPoint`; observer-method non-event parameters are validated as real
  injection points and exposed to BCEs.
- **ravel** — `ConfigCdiExtension` vetoes type-level `@ConfigProperties`
  classes itself (`@Enhancement` + `@Vetoed` — the portable exclusion extension
  never runs on CDI Lite) and re-validates their required fields in
  `@Validation`; the fallback `@Default Config` synthetic bean is skipped when
  a `Config` producer is already registered.
- **vidocq (this harness)** — the container no longer surfaces deployment
  config entries as system properties: the materialized deployment class
  loader makes them visible to MP Config naturally, with correct ordinals and
  `%profile.` semantics (the hack clobbered `config_ordinal` and broke the
  profile TCK tests).

Removing the system-property hack — and Vauban honoring programmatic-lookup
qualifiers again — surfaced accidental couplings in three more bricks, all
fixed the spec way:

- **cyrano** — `RestClientBuilder.build()` resolves
  `microprofile.rest.client.disable.default.mapper` through MP Config (spec
  §8.1); the Rest Client and Telemetry runners now assemble the Ravel Config
  extension, as a complete MP runtime would (the `mp-rest/url` keys and
  `otel.*` settings the TCK archives ship are MP Config properties).
- **dirac** — deprecated `@RegistryType` selections alias the same-named
  scope registries and never resolve `null` (Metrics TCK asserts
  `getScope()` on the legacy path).
- **heisenberg** — the FT metrics recorder publishes in the **base-scope**
  registry (FT 4.1 §9): the FT TCK reads them back through
  `@RegistryType(BASE)`, which had silently resolved `@Default` while
  qualifiers were dropped.
- **humboldt** — `HumboldtExtension` bridges every `otel.*` key from MP
  Config (reflectively; system properties and env vars remain the fallback on
  Config-less runtimes).

The per-brick runners stay green after these changes: ravel 378/378 (Weld),
cyrano 168/168, dirac 127/127, heisenberg 463/463 — so both CDI paths of the
same extensions pass their official TCKs.
