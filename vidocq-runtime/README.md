<p align="center">
  <img src="vidocq-runtime-logo.png" alt="Vidocq" width="300">
</p>

<h1 align="center">Vidocq</h1>

<p align="center">
  <strong>Modular Java SE MicroProfile Runtime</strong><br>
  <a href="https://microprofile.io/">MicroProfile 7.2</a> | <a href="https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban">Vauban CDI Lite</a> | JDK 25 | Java Modules
</p>

<p align="center">
  <img src="https://img.shields.io/badge/JDK-25-orange" alt="JDK">
  <img src="https://img.shields.io/badge/Maven-3.10.0-purple" alt="Maven">
  <img src="https://img.shields.io/badge/CDI-4.1_Lite-blue" alt="CDI">
  <img src="https://img.shields.io/badge/JAX--RS-4.0-green" alt="JAX-RS">
  <img src="https://img.shields.io/badge/license-EPL--2.0%20OR%20EUPL--1.2%20OR%20GPL--2.0--or--later-blue.svg" alt="License">
</p>

---

## What is Vidocq?

Vidocq is a modular Java SE application runtime built on [Vauban](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban) (CDI 4.1 Lite). It progressively implements the MicroProfile 7.2 specifications via a lightweight extension system inspired by Quarkus.

### What Vidocq is

- **CDI Lite on Java Modules**: the container is [Vauban](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban), CDI 4.1 Lite, and every module declares a `module-info.java`.
- **Extensions on CDI Lite**: each MicroProfile specification is an independent extension on top of the container.
- **Build-time generation**: proxies, interceptors and wiring are generated at compile time with the JDK 25 Class-File API rather than at runtime.
- **Virtual threads**: I/O runs on virtual threads, with `ScopedValue` (JEP 487) carrying the `@RequestScoped` context.
- **JDK 25**: the minimum JDK is 25.

Measured figures are recorded in [BENCH.md](BENCH.md); the README makes no comparison with other products.

### Philosophy

- **CDI Lite first**: Vauban generates proxies and interceptors at compile time via the JDK 25 Class-File API
- **MicroProfile extensions**: each spec (REST, Config, Health, ...) is an independent extension
- **Native Java Modules**: each module declares a `module-info.java`
- **Virtual threads ready**: `ScopedValue` (JEP 487) for `@RequestScoped` context

## Quick Start

### Prerequisites

- JDK 25 (Temurin)
- Maven 3.10.0

```bash
# With SDKMAN!
sdk env install
```

### Build

```bash
mvn clean install
```

### Hello World REST

```java
@Path("/hello")
public class HelloResource {

    @Inject
    public HelloResource(MyService service) {
        this.service = service;
    }

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    public String hello() {
        return "Hello from Vidocq! " + service.greet();
    }
}
```

No need for `@RequestScoped`: the `RestScopeExtension` (CDI Build Compatible Extension) adds it automatically to `@Path` classes without an explicit scope.

Entry point:

```java
public class App {
    public static void main(String[] args) {
        Vidocq.main(args);
    }
}
```

```bash
$ curl http://localhost:8080/hello
Hello from Vidocq! ...
```

## Architecture

```mermaid
graph TB
    subgraph "vidocq-runtime-spi"
        SPI[VidocqExtension<br/>VidocqConfig<br/>ExtensionContext]
    end
    subgraph "vidocq-runtime-core"
        BOOT[VidocqBootstrap<br/><i>Lifecycle orchestrator</i>]
        LOADER[ExtensionLoader<br/><i>ServiceLoader</i>]
    end
    subgraph "vidocq-runtime-extensions"
        REST[vidocq-runtime-cassini-rest-extension<br/><i>JAX-RS 4.0 + Grizzly</i>]
    end
    subgraph "Build tools"
        PLUGIN[vidocq-runtime-maven-plugin<br/><i>generate + package</i>]
    end

    SPI --> BOOT
    LOADER --> BOOT
    REST --> SPI
    BOOT --> VAUBAN[Vauban CDI Lite<br/><i>4.1</i>]
    PLUGIN --> VAUBAN
    style BOOT fill:#e1f5fe,stroke:#0288d1,stroke-width:2px
    style REST fill:#fff3e0,stroke:#f57c00,stroke-width:2px
```

```
vidocq/
├── vidocq-runtime-spi                   Extension interfaces (VidocqExtension, VidocqConfig)
├── vidocq-runtime-core                  Bootstrap, extension discovery, lifecycle
├── vidocq-runtime-maven-plugin          Bean indexing (vauban-beans.list) + ZIP packaging
├── vidocq-runtime-extensions/           Runtime extensions, grouped by domain
│   ├── vidocq-runtime-extensions-essentials/       Chappe HTTP transport
│   ├── vidocq-runtime-extensions-jakartaee/   Cassini JAX-RS 4.0, Peano EL 6.0
│   ├── vidocq-runtime-extensions-jakartaee/    Mansart Data / pool / transactions, Noether Persistence
│   ├── vidocq-runtime-extensions-microprofile/     Config, Rest Client, JWT, Metrics, OpenAPI, Telemetry, Health, Fault Tolerance
│   └── vidocq-runtime-extensions-repackaged/       Third-party Java Modules repackages (H2)
└── vidocq-runtime-examples/             Examples
    └── vidocq-runtime-cassini-rest-example      Sample REST application
```

## Extension Mechanism

Extensions implement `VidocqExtension` and are discovered via `ServiceLoader`.

Lifecycle:

1. **configure** — configuration before CDI boot
2. **beforeStart** — add the extension's own beans through the SPI's `ContainerCustomizer`
3. **onStart** — CDI container is ready, start services
4. **onStop** — shutdown (reverse priority order)

```java
public class MyExtension implements VidocqExtension {

    @Override
    public String name() { return "my-extension"; }

    @Override
    public int priority() { return 1000; }

    @Override
    public void onStart(ExtensionContext context) {
        var beanManager = context.beanManager();
    }
}
```

Registration via `META-INF/services/io.vidocq.runtime.spi.VidocqExtension` or `module-info.java`:

```java
provides VidocqExtension with MyExtension;
```

## REST Extension (JAX-RS 4.0)

The REST extension integrates Jersey 4 + Grizzly with the Vauban CDI container:

| Component | Role |
|-----------|------|
| `RestExtension` | Vidocq extension — HTTP server lifecycle |
| `JerseyBridge` | `@Path`/`@Provider` discovery via `BeanManager`, HK2 factories delegating to CDI |
| `EmbeddedServer` | Grizzly server with `@RequestScoped` activation via `ScopedValue` |
| `RestScopeExtension` | BCE adding `@RequestScoped` to `@Path` classes without a scope |

### Configuration

| Property | Default | Description |
|-----------|--------|-------------|
| `vidocq.rest.host` | `0.0.0.0` | Listen host |
| `vidocq.rest.port` | `8080` | Listen port |

### CDI / Jersey Integration

The CDI-Jersey bridge works as follows:

1. `@Path` **classes** are registered in Jersey for routing
2. **HK2 factories** delegate instance creation to the CDI `BeanManager` (`@Any`)
3. Each HTTP request is wrapped in `RequestContext.runInScope()` to activate the CDI `@RequestScoped` context (via JDK 25 `ScopedValue`)

## Configuration

Properties are resolved in order:

1. System properties (`-Dkey=value`)
2. Environment variables (`KEY_NAME`)
3. `vidocq.properties` file on the classpath

## Packaging

```xml
<plugin>
    <groupId>io.vidocq.runtime</groupId>
    <artifactId>vidocq-runtime-maven-plugin</artifactId>
    <executions>
        <execution>
            <goals>
                <goal>generate</goal>
                <goal>package</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

Produces a ZIP distribution:

```
myapp-1.0/
  bin/myapp.sh    Unix launcher (module-path)
  bin/myapp.cmd   Windows launcher
  app/*.jar       Application layer
  lib/*.jar       Runtime and its dependencies
```

### Checking production defaults in the packaged application

From the monorepo root:

```bash
./mvnw -ntp -pl :vidocq-runtime-it-foy-servlet -am verify
```

`PackagedProductionDefaultsIT` runs as part of `verify` (including PR builds that select this project and the nightly
build). It extracts the ZIP and starts its launcher twice without setting a launch mode or profile. The test supplies
loopback HTTPS and a temporary certificate. It checks automatic production mode, an ordinary Servlet response, the
live session timeout, session cookie attributes, and HSTS with and without an explicit opt-in. The development
console, dev service providers and JARs marked `Vidocq-Dev-Only` must be absent from the ZIP. This does not test
their settings when installed.

A synthetic event checks the seven fields of `io.vidocq.security.audit`, independently of the JDK's localized level
name. Routing, retention, access and integrity of the logs are operator decisions.

Under `vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-it-foy-servlet/target/`, `packaged-defaults.txt`
records the build revision, JDK, format and extensions, **not** a pass. Check the three cases in
`failsafe-reports/TEST-io.vidocq.runtime.it.foyservlet.PackagedProductionDefaultsIT.xml` for the current run.
Missing or skipped results are not evidence. The test does not save the application log, cookies or response bodies.

## MicroProfile 7.2 Extensions

Metrics 5.1 is a standalone MicroProfile spec, not part of the 7.2 platform; it is listed here because Vidocq delivers it.

| Spec | Extension | Status |
|------|-----------|--------|
| JAX-RS 4.0 (REST) | `vidocq-runtime-cassini-rest-extension` | Done |
| Jakarta Servlet 6.1 | Foy (`io.vidocq.jakartaee.foy`, in `vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/foy/`) | `vidocq-runtime-foy-servlet-extension` (+ `-codegen`), request and session scopes, next to REST (brick TCK 1707 passing / 1714 run, 7 skipped) |
| MicroProfile Config 3.1 | `vidocq-runtime-ravel-config-extension` | Done |
| MicroProfile Health 4.0 | `vidocq-runtime-knock-health-extension` | Done |
| MicroProfile Metrics 5.1 (standalone, not in the 7.2 platform) | `vidocq-runtime-dirac-metrics-extension` | Done |
| MicroProfile OpenAPI 4.2 | `vidocq-runtime-grimm-openapi-extension` | Done |
| MicroProfile JWT Auth 2.2 | `vidocq-runtime-cervantes-jwt-extension` | Done |
| MicroProfile Telemetry 2.2 | `vidocq-runtime-humboldt-telemetry-extension` | Done |
| MicroProfile Rest Client 4.0 | `vidocq-runtime-cyrano-rest-client-extension` | Done |
| MicroProfile Fault Tolerance 4.1 | `vidocq-runtime-heisenberg-fault-tolerance-extension` | Done |

## Jakarta Servlet 6.1 TCK

The Servlet 6.1 implementation is **Foy** (`io.vidocq.jakartaee.foy`), a component of this monorepo
(`vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/foy/`). It passes the
**official Jakarta Servlet 6.1 TCK** (Eclipse Foundation): 1707 passing / 1714 run, 7 skipped (HTTP/2 server
push), 0 errors, 0 failures, as Foy's `TCK.md` records; the same folder runs the Jakarta WebSocket 2.2 TCK,
737 / 737. Both run in the `TCK nightly` workflow of the monorepo.

> The TCK runner (`foy-tck`) is in the reactor, behind the `tck` Maven profile: a plain `mvn install` neither
> downloads nor runs anything from the TCK. From Foy's folder:

```bash
./run-official-tck-servlet6.1.sh                     # smoke test
./run-official-tck-servlet6.1.sh --all               # full suite
./run-official-tck-servlet6.1.sh -Dtest=ServletTests # a targeted class
```

`install-tck.sh` installs the TCK artifacts, which are not on Maven Central, from the bundle Eclipse publishes.
Details in Foy's `README.md` and `TCK.md`.

## License

[EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later](LICENSE)
