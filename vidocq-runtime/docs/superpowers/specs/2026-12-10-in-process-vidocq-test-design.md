# In-process `@VidocqTest`, out-of-process `@VidocqIntegrationTest`

Date: 2026-12-10. Status: design, awaiting the maintainer's approval. No code before it.
Decisions of the maintainer on 2026-12-10: approach B; one layer per configuration (§3); a second freeze of the
build compatible extensions at `process-test-classes` (§2); a boot-scoped configuration source for
`@VidocqTest(properties)` (§3); the test round's outputs follow vauban#101, superset files that shadow the main
ones, binary indexes merged too (§2, corrected the same day: an earlier draft renamed every file).

## Intent

A Vidocq application test cannot reach a bean today. `@VidocqTest` starts the application in a JVM of its own and
talks to it over HTTP: an `@Inject` field of the test class is left `null`, without an error. A user who wants to test
a service, or read a configuration value, has no way to do it through the runtime. `@VaubanTest` starts a bare
container without the runtime's extensions, so `@ConfigProperty` and every other extension-provided bean are missing.

Quarkus answers both needs with two annotations, and Vidocq follows it:

| Quarkus | Vidocq after this change | Where the application runs |
|---|---|---|
| `@QuarkusTest` | `@VidocqTest` (new behaviour) | In the test JVM; the test instance is a bean, `@Inject` works |
| `@QuarkusIntegrationTest` | `@VidocqIntegrationTest` (today's `@VidocqTest`, renamed) | In a JVM of its own, HTTP only |

## Goals

- `@VidocqTest` boots the application in the test JVM, **in its Vauban application layer** (the
  `VaubanClassLoader`, its source and transformer plugins), as in production, and gives the test instance its
  injections: `@Inject`, qualifiers, `@ConfigProperty`, any bean of any extension.
- The test can still call the application over HTTP: the `VidocqApplication` and `@VidocqUrl` parameters keep
  working under `@VidocqTest`, so every existing `@VidocqTest` class keeps compiling and, in most cases, passing.
- `@VidocqIntegrationTest` keeps today's behaviour exactly.
- Works under Maven (Surefire) and IntelliJ, from `vidocq test` / continuous testing, with dev services.

## Non-goals

- Mocking (`@InjectMock`), test profiles, alternatives per test class. They can come later on the same base.
- Native or packaged-image testing: that is `@VidocqIntegrationTest`'s territory.
- Restarting the application between test methods.

## Anti-goals

- A test that runs against something other than the production layer: booting from the boot layer without the
  `VaubanClassLoader` would test code that never runs in production (unwoven classes).
- Runtime reflection or a `java.lang.reflect.Proxy` to inject the test instance, when Vauban can generate the code
  (ecosystem rule; "Fix Vauban before a reflective fallback").
- A test failure that does not say where the application broke: the startup failure must surface in the test report.

## What the spike proved (2026-12-10)

Throwaway spike (Maven 3.10.0, Surefire 3.5.5, JUnit 6.0.3, Java 26, runtime 0.6.0-SNAPSHOT `01e27a30`, a copy of a
`vidocq create` application with Cassini REST and Ravel Config), green under Maven and in IntelliJ:

1. **JUnit loads the test class from the application layer.** A `LauncherSessionListener` (registered through
   `META-INF/services`), at session open, merges `target/classes` and `target/test-classes` into one exploded
   directory, sets `vidocq.app.path` to it and calls `VidocqAppLayer.installIfConfigured()`. That leaves the
   `VaubanClassLoader` as the thread context class loader, and JUnit's discovery loads test classes through it: the
   test class reported loader `VaubanClassLoader`, module `fr.test.test` of the application layer. No façade class
   loader was needed, unlike Quarkus (whose 616-line `FacadeClassLoader` deals with class-path loaders and several
   applications per profile).
2. **The layer module holds the test packages.** The descriptor javac writes has no `ModulePackages` attribute, so the
   exploded module's packages are scanned and include the test ones. Two controller calls were needed on top:
   `addReads(module, junitModule)` and `addOpens(module, package, junitModule)` for each package, what Surefire does
   for the boot-layer module with `--add-reads`/`--add-opens`.
3. **The runtime boots in the test JVM, in the layer.** `VidocqBootstrap.create().configure().start()` from the
   extension's `beforeAll`: launch mode `test`, 5 extensions, 130 ms, startup report `anomalies none`, no warning.
   `@Inject @ConfigProperty(name = "greetings.name") String name` received the configured value, and
   `@Inject HelloResource resource` answered `resource.hello()`.

Shortcuts the spike took, which this design replaces:

- It read `VidocqAppLayer.INSTALLED` by reflection (`--add-opens io.vidocq.runtime.core/...`) to reach the layer's
  `ModuleLayer.Controller`.
- It injected the test instance through `BeanManager.getInjectionTargetFactory(...).createInjectionTarget(null)`,
  resolved by Vauban at run time.
- It copied the two directories into a temporary folder at every session.
- It did not try: several test classes sharing an application, HTTP calls from an in-process test, dev services,
  a run that mixes `@VidocqTest`, `@VidocqIntegrationTest` and plain unit tests.

## Approaches considered

- **A. Boot the application from the boot layer of the test JVM** (`vidocq.dev.layer=false`-like). Surefire already
  patches the test classes into the application module, so no loader work at all. Rejected: the application would run
  without the `VaubanClassLoader` and its transformers, which production always has; a test could pass on code that
  never runs (anti-goal).
- **B. The production layer, built before JUnit's discovery, test classes loaded from it** (Quarkus 3.22+ model).
  **Chosen** by the maintainer after the spike showed it holds under Maven and IntelliJ.
- **C. Inject the instance JUnit creates through an `InjectionTarget`, test class not a bean.** Proven by the spike
  but rejected as the final mechanism: Vauban resolves the injection points at run time, where the ecosystem rule asks
  for generated code. Kept as the spike's stand-in only.

## Design

### 1. The test layer (`vidocq-runtime-core`)

A small API in `vidocq-runtime-core` replaces the spike's reflection. It sits in a package of its own, exported
without qualification and documented as internal, for the JUnit support only. *(Author's call: a qualified export to
`io.vidocq.runtime.junit` cannot work, since in an application that test-scope jar stays on the class path, in the
unnamed module, as its `pom.xml` and `module-info.java` explain.)* It can:

- install the application layer from a list of directories that form **one** module (main classes, then test
  classes), with the parent loader and boot layer of the test JVM;
- give that module, and each of its packages, the reads and opens the test libraries need (the modules or unnamed
  module JUnit and the test libraries are in), through the layer's controller;
- expose the installed layer's loader.

In that module the test output comes before the main output, as `--patch-module` orders them: see §2. How the two
directories become one module is the builder's call, between: copying them into
`target/vidocq-test-layer/` (the spike's way, IDE-proof, costs a copy per session, needs a freshness check), or
teaching `VaubanLayerFactory`/`VaubanClassLoader` a module made of several roots (no copy, but touches
`vauban-classloader`, so a Vauban pull request of its own). The second is preferred if the class index and resource
lookup of `VaubanClassLoader` take several roots without a rewrite.

The application layer split (`vidocq.app.layer=all|classes`, `vidocq.app.layer.keep`) applies as under `vidocq:run`:
the test libraries themselves (JUnit, AssertJ, ...) always stay outside the layer.

### 2. Test classes as beans, and the test round outputs

The test instance comes from the container, as in Quarkus (`runningQuarkusApplication.instance(testClass)` after
`TestsAsBeansProcessor` made it a bean at build).

**What exists (vauban#101).** The Vauban processor already runs on the test sources of a Vidocq application and
emits, per package, `_VaubanComponentsTests` next to the main `_VaubanComponents`; `ComponentProviders
.withTestCompanions` loads it right after the main provider, through the lookup the main provider grants (no
`provides` clause can name it). In the spike application it holds the annotation metadata of `@ConfigProperty`, but
`create()` does not know the test class: the class carries no bean-defining annotation.

**The test class as a bean.** `@VidocqTest` is a `@Stereotype` that carries `@Dependent` (and `@ExtendWith`), so the
processor treats an annotated class as a bean of the test round: `create()` and generated injectors in
`_VaubanComponentsTests`, no reflection. To check first: the processor recognises a stereotype declared in another
module (`vidocq-runtime-junit`), as CDI Lite requires; if not, that is a `[VAUBAN]` fix with its own test.

**Test round outputs shadow the main ones (vauban#101).** The test compilation writes its indexes under the main
names (`META-INF/vauban-beans.list`, the required opens, the runtime BCE list, `FrozenContexts`), and
`VaubanProcessor.mergeMainRoundIndexes` adds the main lines to each: with `--patch-module`, Surefire and IntelliJ
put `test-classes` before `classes`, so the test file hides the main one and must hold it. The module of §1 keeps
that order (test output over main output) and needs nothing more for these files. Only the provider class needs a
name of its own, `_VaubanComponentsTests`, since two classes cannot be merged. Renaming the files instead would
contradict vauban#101 and change every reader (`ContainerScanner`, `LoadTimeWeaving`, `VaubanClassLoader`,
`GenerateStamp`, `ScanSelection`, ...).

**The gap to close.** Two indexes are not merged today, and a test compilation that writes one next to the main one
only gets a warning: `META-INF/vauban-synthetic-metadata.properties` (`bean.N.*`/`observer.N.*` keys, so a merge
renumbers) and `META-INF/vauban-enhancements.properties` (class to added annotations, a union). The test round
merges them like the others. The gap exists today for any patched-module test run with a synthetic bean or an
enhancement in a test.

**A second freeze for tests** (maintainer's decision). `vidocq:generate` freezes the build compatible extensions at
`process-classes`, before the test compilation, so no extension phase sees a test bean (Ravel's `ConfigStartCheck`
would miss a key only a test injects; a synthetic bean a test needs would get no client proxy). A second run at
`process-test-classes`, over the deployment path test output first, writes its record under the same names in
`target/test-classes`. It covers the main classes as well and shadows the main record the same way the indexes do;
the main record stays as it is for packaging. Without a test record
(an IDE run before any `process-test-classes`), the start behaves as without a freeze and the startup report says so.

The `[VAUBAN]` part is: merging the two binary indexes in the test round, proving that a record frozen over
`[test output, main output]` into the test output is found and valid for that deployment (and the main record for
the main one), and the stereotype check, with a fix if it fails. Own pull request, own test
in `vauban/` without the runtime, CDI TCK green (AGENTS.md).

### 3. JUnit integration (`vidocq-runtime-junit`)

- **`LauncherSessionListener`** (`provides` in `module-info.java` **and** `META-INF/services`: on the class path a
  `provides` is ignored). It installs a **façade class loader** as the TCCL: the façade creates the test layer the
  first time discovery asks for a class annotated `@VidocqTest`, and returns that class from the layer; every other
  class (plain unit tests, `@VidocqIntegrationTest` classes) loads as it does today. The spike installed the layer
  unconditionally; this is the builder's refinement so that a module without in-process tests pays nothing, and the
  check for the annotation must not initialise the class (read the class file, or a throwaway loader, as Quarkus does).
- **One layer per configuration** (maintainer's decision). JUnit loads the test classes during discovery, before any
  `beforeAll`, so the configuration a class needs must be known then: the façade reads `@VidocqTest(properties)`
  from the class file (Class-File API, without initialising the class) and loads the class from the layer of that
  configuration, created on first need. Reusing one layer for another configuration would mean a second Vauban boot
  in the same layer, which nothing does today (every reload goes through `VidocqAppLayer.resetForReload()` and a
  fresh layer). A `ClassOrderer` groups classes by configuration, as Quarkus does for profiles, so that each
  application starts once.
- **`@VidocqTest(properties)`** (maintainer's decision): a configuration source scoped to that start, added to
  `VidocqBootstrap` above `vidocq.properties` and below nothing else the test JVM sets on purpose; no system property
  is touched, so the other tests of the JVM do not see them. Keys that act only when a JVM launches
  (`java.util.logging.config.file`, `java.*`, `jdk.*`, ...) are refused with a message that points to
  `@VidocqIntegrationTest`; the example `TodoResourceWarningLoggingTest` moves to it.
- **`module`** stays on `@VidocqIntegrationTest` only *(author's call)*: in-process, the test class is a bean of the
  application module and lives in it. The `vidocq-runtime-junit` tests that name another module move to
  `@VidocqIntegrationTest` in the rename pull request.
- **`VidocqTestExtension`** (new behaviour, replaces today's under the same name):
  - `beforeAll`: start the application of the class's configuration if it is not running; stop the application of
    the previous configuration first;
  - `TestInstanceFactory`: the test instance is the container's bean for the test class;
  - parameters: `VidocqApplication` and `@VidocqUrl URI|String` keep working (an in-process implementation: URL of
    the `default` Chappe listener, bound on `127.0.0.1` port `0`, read from the runtime rather than a port file);
    `VidocqApplication.log()` returns what the application logged since it started, or is documented as empty
    in-process: builder's call;
  - the application stops at the end of the JUnit session (a `LauncherSessionListener#launcherSessionClosed`), not
    after each class.
- **Dev services**: the test JVM already holds the dev-service properties (`vidocq.dev.provided.*`); in-process they
  are simply visible to the application, which removes `ApplicationLaunch.devServiceProperties` from this path.
- **Launch mode** `test`, host `127.0.0.1`, port `0`: same defaults as the out-of-process launch.

### 4. `@VidocqIntegrationTest`

Today's `VidocqTest`, `VidocqTestExtension` and `ApplicationLaunch`, renamed (`VidocqIntegrationTest`,
`VidocqIntegrationTestExtension`), behaviour unchanged, including its module-path and layer-split handling.

### 5. Pull requests, in order

1. `[VAUBAN]` The two binary indexes merged in the test round, the test-output freeze proven, and the stereotype
   check (§2). Own test, CDI TCK. (If the multi-root module is chosen in §1, it is a second
   `[VAUBAN]` pull request.) The runtime part of the second freeze (the `vidocq:generate` execution at
   `process-test-classes`) goes with step 4.
2. `[RUNTIME]` The test-layer API in `vidocq-runtime-core`, with its tests (a layer of two roots, reads and opens).
3. `[RUNTIME]` `@VidocqIntegrationTest`: the rename of today's annotation, every use in the monorepo moved to it
   (examples, `vidocq-runtime-it-create`, Chappe listener test, plugin and tooling tests), `@VidocqTest` left as
   today until step 4. Docs say which is which.
4. `[RUNTIME]` The in-process `@VidocqTest`: listener, façade, extension, parameters, lifecycle. The scaffolder
   (`ProjectScaffolder`) keeps generating `@VidocqTest`, now with an injection example. Docs: `testing.adoc`,
   `migrating-from-quarkus.adoc` (its table says today "`@Inject` in the test: None"), the other migration pages,
   `whats-new.adoc`.

Each pull request runs the SonarQube branch analysis before its first push.

## Tests

- `vidocq-runtime-junit`: an application module under `src/test` with a `@VidocqTest` class that injects a bean,
  a `@ConfigProperty` and calls the application over HTTP; a `@VidocqIntegrationTest` class and a plain unit test in
  the same run; two `@VidocqTest` classes sharing one start (assert one boot in the log or through a counter); a
  class with other `properties` causing a restart.
- `vidocq-runtime-it-create`: `vidocq create` then `mvn verify` with the generated in-process test.
- A failing start: the test reports the startup exception, not a `NullPointerException` in the test body.
- IntelliJ: manual check documented in the pull request (the spike was green there).

## Open points for the builder

- Copy versus multi-root module (§1).
- How the synthetic metadata merge renumbers its entries (§2).
- `VidocqApplication.log()` in-process (§3).
- Whether `@VidocqTest` and `@VidocqIntegrationTest` classes may share one Surefire run without the in-process
  application's static state (`Vidocq.CURRENT`, the common pool's thread factory) leaking into the other.

## Decisions taken (2026-12-11)

- **Copy, not a multi-root module (§1).** Vauban maps a module to one archive, so the outputs are merged into one
  directory per content (a digest of the files), never replaced: concurrent Surefire forks end on the same directory,
  and a JVM reading a merge never sees it change (Vidocq/vidocq#1042). Approved by the maintainer.
- **The test-layer API lives in `io.vidocq.runtime.core`**, not in a package of its own: it needs `VidocqAppLayer`'s
  package-private installed-layer state (Vidocq/vidocq#1042). Approved by the maintainer.
- **Between steps 3 and 4, `@VidocqTest` stays an identical alias** of `@VidocqIntegrationTest`: existing projects keep
  working until the in-process `@VidocqTest` replaces it. Chosen by the maintainer.
