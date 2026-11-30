# foy-tck

Conformance harness and runner for the **Jakarta Servlet 6.1 official TCK**
against Foy (transport chappe, CDI vauban).

`foy-tck` is an **in-reactor module gated behind the `tck` Maven profile**:
a plain `./mvnw install` neither downloads nor runs anything TCK-related.
Run it through `../run-official-tck-servlet6.1.sh` (recommended) or
`./mvnw -Ptck,tck-official -pl foy-tck test`.

Historical note: the module used to live out of the reactor because
ShrinkWrap Maven Resolver 3.3 could not parse Model 4.1.0 POMs; that
constraint disappeared with the move to Maven 3.9.16 / Model 4.0.0.

This module:

1. Exposes a **programmatic harness** (`ServletTestHarness`) that starts a
   local Chappe server with our servlet bridge, usable from JUnit
   without an external container.
2. Contains an **Arquillian** adapter (`VidocqDeployableContainer`) that
   packs the TCK's ShrinkWrap `WebArchive` archives onto this harness.
3. Runs the **Jakarta Servlet 6.1.0 TCK** (Eclipse Foundation) via the
   Maven profile `-Ptck-official`.

## User Workflow

### Prerequisites: install TCK artifacts

The Eclipse Foundation TCK is **not** published on Maven Central. From the Foy
folder, `install-tck.sh` downloads the bundle, checks it and installs its three
artifacts (`jakarta.tck:servlet-tck:6.1.0` pom, `servlet-tck-runtime:6.1.0`,
`servlet-tck-util:6.1.0`) once:

```bash
./install-tck.sh            # install if missing (idempotent)
./install-tck.sh --force    # download and install again
./install-tck.sh --verify   # only check (exit 1 when missing)
```

- The bundle is
  https://download.eclipse.org/jakartaee/servlet/6.1/jakarta-servlet-tck-6.1.0.zip;
  its SHA-256, `1170697a87622a920bd50f0a68ed594c6efc5e17dd370566312194c4e12bec29`,
  is the one Eclipse publishes next to it (`.zip.sha256`), pinned in the script.
  `TCK_URL` (a `file://` URL works for an offline copy) and `TCK_SHA256` override them.
- The artifacts are installed as the bundle's own `artifacts/artifact-install.sh`
  installs them (explicit coordinates, generated POMs), the way
  `tck-baseline.txt` was measured.
- They go into `.tck-repository/` in the Foy folder, the local repository
  `run-official-tck-servlet6.1.sh` reads (`TCK_LOCAL_REPOSITORY` moves both), with
  `-Dmaven.repo.local.tail=$HOME/.m2/repository`: nothing is written into
  `~/.m2/repository`. Artifacts installed there by hand before still count.

### Running the TCK

From the Foy folder of the monorepo:

```bash
./run-official-tck-servlet6.1.sh                     # smoke test (DoDestroyedTest)
./run-official-tck-servlet6.1.sh --all               # full TCK suite (~11 min)
./run-official-tck-servlet6.1.sh -Dtest=ServletTests # an entire test class
./run-official-tck-servlet6.1.sh -Dtest=ServletTests#DoInit1Test   # a single method
./run-official-tck-servlet6.1.sh --family compat     # one family: api | spec | pluggability | compat
./run-official-tck-servlet6.1.sh --failing           # only the classes failing in tck-baseline.txt
./run-official-tck-servlet6.1.sh --no-install --family api   # skip the reactor install
./run-official-tck-servlet6.1.sh --dry-run --failing # print the Maven commands only
```

Options (all combinable except where noted):

| Option | Effect |
|--------|--------|
| `--all` | Runs the whole suite. |
| `--family <api\|spec\|pluggability\|compat>` | Runs one TCK family (`-Dtest='servlet/tck/<family>/**/*'`). |
| `--failing [tally-file]` | Runs only the classes whose bad count (3rd column) is above 0 in the tally (default `foy-tck/tck-baseline.txt`, format `<fqcn> <run> <bad>`, produced by `foy-tck/tck-tally.sh`). Combined with `--family`, narrows to that family. |
| `--no-install` | Skips `./mvnw -ntp install -DskipTests`; use it when the code has not changed since the last install of the script. |
| `--dry-run` | Prints the Maven commands without running them. |
| `-Dtest=...` | Forwarded to surefire; cannot be combined with `--family` / `--failing`. |
| `-h`, `--help` | Prints the usage. |

`--family` and `--failing` also pass `-Dsurefire.failIfNoSpecifiedTests=false`.
Unknown options print the usage and exit with status 2.

Unless `--no-install` is given, the script installs the Foy reactor
(`./mvnw -ntp install -DskipTests`), then runs
`./mvnw -ntp -Ptck,tck-official -pl foy-tck test` with the selection.

Both calls read and write a local repository private to the checkout,
`.tck-repository/` in the Foy folder (`TCK_LOCAL_REPOSITORY` moves it), above
`~/.m2/repository`, which they only read (`-Dmaven.repo.local=…
-Dmaven.repo.local.tail=$HOME/.m2/repository`): the install of a branch never
replaces the published Foy snapshot the other builds of the machine resolve
(BUG-20261123-57). The TCK artifacts `install-tck.sh` installs are found there,
and so are those installed into `~/.m2` by hand before.

The TCK builds its archives with ShrinkWrap Maven Resolver, offline
(`CommonServlets`: `slf4j-simple` and what it needs, from the workdir pom
`src/test/tck-resources/pom.xml`). ShrinkWrap reads one local repository, the
one Maven writes (`maven.repo.local`, which Surefire hands to the fork), and
knows nothing of `maven.repo.local.tail`: a file Maven found in
`~/.m2/repository` is absent for it. The `tck-official` profile therefore
copies every file of that resolution into the repository Maven writes
(`copy-tck-archive-libraries`: the jars and POMs of `slf4j-simple` and
`slf4j-api`, the POMs of `slf4j-parent` and `slf4j-bom`), and leaves alone a
file already there (BUG-20261130-13). A change of `tck.slf4j.version` changes
the workdir pom too, and the list if the new version has other parents.

### CI Integration

A pull request runs no TCK. The `TCK nightly` workflow of the monorepo runs
this one in its job `tck / FOY`, once a day, on demand on a branch and for a
release: Foy's root POM declares
`./install-tck.sh && ./run-official-tck-servlet6.1.sh --no-install --all` in
`ci.tck.command` (the workflow has already installed Foy and its upstream). The
run fails on a red test: every test but the 7 HTTP/2 push ones passes
(`tck-baseline.txt`). Until 2026-11-28 it ran only by hand, the artifacts being
out of any runner's reach (BUG-20261123-65).

## Programmatic Harness

Usable independently of the TCK, for ad hoc JUnit tests:

```java
try (var h = ServletTestHarness.builder()
        .servlet("/hello", new HelloServlet())
        .filter("/*", new LoggingFilter())
        .errorPage(404, "/notFound")
        .contextPath("/app")
        .securityProvider(myProvider)
        .start()) {
    HttpResponse<String> r = h.get("/app/hello?name=alice");
    assertEquals(200, r.statusCode());
}
```

Supported features:

- `servlet`, `filter`, `listener`, `errorPage`, `contextPath`,
  `securityProvider`, `sessionTimeoutMinutes`, `localeEncodingMappings`,
  `contextInitParams`, `servletContainerInitializer`
- Binds port 0 and reads the port the server got, so no other process can take it first
- `AutoCloseable`: `close()` undeploys the application first (`destroy()`, `contextDestroyed`), while the
  server still serves, so a WebSocket peer gets its 1001 Close frame; then it unmounts the application and
  stops the server it started

## Jakarta Servlet 6.1 TCK Conformance Status

Current figures: see `../TCK.md`.

## Arquillian Implementation

`VidocqDeployableContainer` is registered via the SPI
`org.jboss.arquillian.core.spi.LoadableExtension` in
`src/test/resources/META-INF/services/`.

It:

1. Reads the ShrinkWrap `WebArchive` passed by `@Deployment`.
2. Scans `/WEB-INF/classes/*.class` for `@WebServlet/@WebFilter/@WebListener`.
3. Parses `WEB-INF/web.xml` (servlets, filters, listeners, error-pages,
   context-params, session-timeout, locale-encoding-mapping-list).
4. Discovers `ServletContainerInitializer` via
   `META-INF/services/jakarta.servlet.ServletContainerInitializer`.
5. Starts a `ServletTestHarness` and exposes its URL in an `HTTPContext`.
6. Supports multi-deployment (several WARs in parallel, used
   by `DispatchTests`).

**Signature test.** The `sigtest` profile runs the TCK's own `servlet.tck.signature.ServletSigTest`
(signature file `jakarta.servlet.sig_6.1` from `servlet-tck-runtime`) against the
`jakarta.servlet-api` 6.1.0 jar Foy runs on, plus the JDK `java.base` module extracted with `jimage`
into `target/jimage` (the whole JDK is extracted, which is slow and large on a clean run):

    ./mvnw -ntp -Ptck,tck-official,sigtest -pl foy-tck test -Dtest=ServletSigTest \
        -Dsurefire.failIfNoSpecifiedTests=false

Build-time dependencies of the profile only: `jakarta.tck:sigtest-maven-plugin:2.5` (test scope, it
provides `com.sun.tdk.signaturetest`) and `maven-dependency-plugin` (copies the API jar). The latest
result is in [`TCK.md`](../TCK.md).
