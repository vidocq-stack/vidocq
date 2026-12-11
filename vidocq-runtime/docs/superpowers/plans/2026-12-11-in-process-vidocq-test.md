# In-process `@VidocqTest` (PR 4) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `@VidocqTest` boots the application in the test JVM, in its Vauban application layer, and the test
instance is the container's bean for the test class: `@Inject`, qualifiers and `@ConfigProperty` work. The
`VidocqApplication` and `@VidocqUrl` parameters still reach it over HTTP.

**Architecture:**
- A JUnit `LauncherSessionListener` puts a façade class loader in front of discovery. For a class annotated
  `@VidocqTest` (read from its class file, the class is not initialised), the façade returns the class from a
  `TestApplicationLayer` (#1042), one layer per configuration. Every other class loads as before.
- The new `VidocqTestExtension` boots the runtime in that layer, through `VidocqBootstrap` with properties scoped to
  that start. Its test instances are beans, because `@VidocqTest` becomes a `@Stereotype @Dependent`; vauban#101 and
  #1027 generate them in `_VaubanComponentsTests`.
- A second `vidocq:generate` run, at `process-test-classes`, freezes the build compatible extensions over the test
  deployment.

**Tech Stack:** Java 25, Java Modules, JUnit 6 (Jupiter and Platform Launcher), Vauban, Class-File API, Maven
plugin API.

**Spec:** `vidocq-runtime/docs/superpowers/specs/2026-12-10-in-process-vidocq-test-design.md` (§2 "A second freeze
for tests", §3, §5 item 4, Tests, Decisions taken).

## Global Constraints

- Branch `feat/in-process-vidocq-test` from `origin/main`. Title: `[RUNTIME] feat(junit): the in-process @VidocqTest (step 4)`.
- No runtime reflection to inject the test instance: the bean comes from the generated `create()` (anti-goal of the
  spec). No `java.lang.reflect.Proxy`. No new dependency (`junit-platform-launcher` moves from `test` to `provided`
  scope).
- No system property touched to configure the application: `@VidocqTest(properties)` lives in a configuration source
  scoped to the start. The one exception is JUnit's own `junit.jupiter.testclass.order.default`, set only when absent
  (Task 3).
- On the class path a `provides` is ignored: every service gets `module-info.java` **and** `META-INF/services`, plus a
  test that reads the services file (memory: class-path-needs-meta-inf-services).
- Signed, signed-off commits with `Co-Authored-By:`. The licence header is copied from a sibling file. The build
  uses a scratch Maven repository, never `~/.m2`. The SonarQube branch analysis runs before the first push.
- Error Prone runs only in CI: no `NonApiType`, and an unread catch parameter is `_`. Since the plugin changes, the
  plugin's invoker ITs run locally with `-Pit`.
- `@VidocqIntegrationTest` keeps its behaviour; it no longer accepts `@VidocqTest`, whose alias ends here.

**Rulings this plan takes (report them to the maintainer):**
1. **In-process means `classes` mode.** The libraries stay where Surefire put them, in the test JVM's boot layer,
   and only the application module (test output over main output) goes into the layer: `libraries = List.of()`.
   Putting them in the layer too would define each library twice next to its boot-layer twin. Spec §1 asked the
   layer split to apply as under `vidocq:run`.
2. **`@VidocqTest` keeps `properties` only.** `module` and `startupTimeoutSeconds` move to `@VidocqIntegrationTest`
   alone: in-process, the test class lives in the application's module (spec §3), and nothing is waited for over a
   process boundary.
3. **`VidocqApplication.log()` in-process returns what the application logged since its start.** A
   `java.util.logging` handler on the root logger, installed at the start and removed at the stop, keeps the
   formatted records: the runtime logs through `System.Logger`, so through JUL. The maintainer approved it on
   2026-12-11, in place of an empty `log()`.
4. **JUnit's class order.** `VidocqTestClassOrderer` groups the classes by configuration. The listener sets it as
   `junit.jupiter.testclass.order.default` only when the property is absent; with a user's own orderer, each change
   of configuration restarts the application.

## Review Focus

1. **A `@VidocqTest` class whose package holds no main bean.** Vauban writes `_VaubanComponentsTests` only next to a
   `_VaubanComponents`, so the class is not a bean. The expected failure names the class and that rule, not an
   `UnsatisfiedResolutionException`. Pinned in Task 4.
2. **A start that fails** (a required configuration key missing). The test fails with the startup exception as its
   cause, and the next class with another configuration still starts. Pinned in Task 5.
3. **A run that mixes `@VidocqTest`, `@VidocqIntegrationTest` and plain unit tests.** The last two load from the
   test JVM's loader, exactly as before. Pinned in Task 5.
4. **An IDE run before `process-test-classes`.** With no test freeze record, the start behaves as without a freeze.
   Pinned in Task 2: no test classes means no record and no failure.
5. **Ports.** The in-process application binds port `0` on `127.0.0.1`, so a `vidocq dev` on 8080 does not break a
   test. `@VidocqUrl` names the bound port. Pinned in Task 4.

---

### Task 1: Properties scoped to one start (`vidocq-runtime-core`, Ravel extension)

**Files:**
- Create: `vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/config/StartPropertiesConfigSource.java`
- Modify: `vidocq-runtime-core/.../VidocqBootstrap.java`, and the core's `META-INF/services/io.vidocq.runtime.spi.config.ConfigSource`
- Create: `vidocq-runtime-ravel-config-extension/.../ravel/StartPropertiesMpConfigSource.java`, with its
  `provides org.eclipse.microprofile.config.spi.ConfigSource` and the services file
- Test: `vidocq-runtime-core/.../config/StartPropertiesConfigSourceTest.java`, `vidocq-runtime-ravel-config-extension/.../StartPropertiesMpConfigSourceTest.java`

**Interfaces:**
- Produces: `public VidocqBootstrap properties(Map<String, String> properties)`, called before `configure()`. Its
  Javadoc says: internal, for `@VidocqTest`.
- Produces: `public static Map<String, String> StartPropertiesConfigSource.current()`. It holds the map of the
  bootstrap now configuring or running; the map is set by `properties(...)` and cleared by `shutdown()`.
- Ordinal **450**, above system properties (400). Name `start properties`.

- [ ] **Step 1: Write the failing tests.**
  - `aStartPropertyWinsOverSystemPropertiesAndVidocqProperties`: under `VidocqConfigImpl` built from the native
    sources, a key set as a system property and in the start properties reads as the start value.
  - `theStartPropertiesAreGoneAfterShutdown`: `current()` is empty once the start has stopped.
  - `ravelSeesTheStartProperties`: `ConfigProvider.getConfig(loader).getValue("acme.k", String.class)` reads the
    start value.
- [ ] **Step 2:** Run them and see them fail on `cannot find symbol`.
- [ ] **Step 3:** Implement. The native source and the MP source both read `current()`.
- [ ] **Step 4:** Run `-pl vidocq-runtime/vidocq-runtime-core,<ravel ext> verify`. The tests pass, and so does each
  module's existing services-file test.
- [ ] **Step 5:** Commit: `feat(core): configuration scoped to one start, for the in-process @VidocqTest`

### Task 2: The test freeze, `vidocq:generate-tests` (Maven plugin, parent)

**Files:**
- Create: `vidocq-runtime-maven-plugin/.../VidocqGenerateTestsMojo.java`
  (`@Mojo(name = "generate-tests", defaultPhase = PROCESS_TEST_CLASSES, requiresDependencyResolution = TEST)`)
- Modify: `VidocqGenerateMojo.java`, which extracts `freezeExtensions(List<Path> deployment, Path into)` so that
  both goals share it.
- Modify: `vidocq-runtime-parent/pom.xml`, which adds the execution `generate-tests` next to `vidocq-test-path`.
- Test: `VidocqGenerateTestsMojoTest.java`

**Interfaces:**
- The deployment is `[testOutputDirectory, outputDirectory, the jars freezeExtensions already uses]`. The record is
  written into `testOutputDirectory` under the names the main freeze uses. The goal skips when `testOutputDirectory`
  does not exist, and with `vidocq.generate.skip` or `vidocq.freezeExtensions=false`.

- [ ] **Step 1: Write the failing tests.**
  - `theTestRecordIsWrittenIntoTheTestOutput`: the fixture project's test classes add a `BuildCompatibleExtension`
    service, and the record in `target/test-classes` lists it while the main record does not.
  - `noTestClassesNoRecord`: no `target/test-classes`, the goal logs at debug and succeeds.
- [ ] **Step 2:** Run them and see them fail.
- [ ] **Step 3:** Implement, and bind the goal in `vidocq-runtime-parent`.
- [ ] **Step 4:** Run `-pl vidocq-runtime/vidocq-runtime-maven-plugin verify`, then the plugin's invoker ITs with
  `-Pit`. Expected: green.
- [ ] **Step 5:** Commit: `feat(maven): freeze the build compatible extensions over the test deployment`

### Task 3: The configuration of a test class, read from its class file (`vidocq-runtime-junit`)

**Files:**
- Create: `vidocq-runtime-junit/.../junit/TestConfiguration.java` (package-private record)
- Create: `vidocq-runtime-junit/.../junit/VidocqTestClassOrderer.java` (public)
- Test: `TestConfigurationTest.java`, `VidocqTestClassOrdererTest.java`

**Interfaces:**
- Produces: `record TestConfiguration(List<String> properties)`, sorted, which is the layer key.
- Produces: `static Optional<TestConfiguration> of(String className, ClassLoader resources)`, which reads
  `RuntimeVisibleAnnotations` with the Class-File API along the superclass chain (`@Inherited`). A nested class
  (`$` in its name) takes its outermost class's configuration. `Optional.empty()` means the class is not a
  `@VidocqTest` class.
- Produces: `static void checkInProcess(List<String> properties)`. It throws `IllegalArgumentException` on a key
  starting with `java.`, `jdk.` or `sun.`, or equal to `java.util.logging.config.file`, with this message:
  `<key> acts when a JVM starts: @VidocqTest runs in the test JVM. Use @VidocqIntegrationTest(properties) for it.`

- [ ] **Step 1: Write the failing tests.**
  - `aClassWithoutTheAnnotationHasNoConfiguration`
  - `thePropertiesAreReadWithoutInitialisingTheClass`: a fixture with a static initialiser that throws.
  - `aSubclassInheritsTheConfiguration`
  - `aNestedClassHasItsOuterClassConfiguration`
  - `twoOrdersOfTheSamePropertiesAreOneConfiguration`
  - `aJvmLaunchKeyIsRefusedWithTheWayOut`
  - `classesAreGroupedByConfigurationPlainOnesFirst`
- [ ] **Step 2:** Run them and see them fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `-pl vidocq-runtime/vidocq-runtime-junit verify`. Expected: green.
- [ ] **Step 5:** Commit: `feat(junit): the configuration of a @VidocqTest class, read from its class file`

### Task 4: The in-process `@VidocqTest` (listener, façade, extension), and its integration test module

**Files:**
- Modify: `VidocqTest.java`. It becomes `@Stereotype @Dependent @Inherited @ExtendWith(VidocqTestExtension.class)`
  with `String[] properties() default {}`.
- Modify: `VidocqIntegrationTestExtension.java`. It drops the alias branch; its `AliasFixture` test goes.
- Create:
  - `VidocqTestSessionListener.java` (public, `LauncherSessionListener`)
  - `TestLayerFacade.java` (package-private `ClassLoader`)
  - `VidocqTestExtension.java` (public)
  - `InProcessApplications.java` (package-private: the running application, one at a time)
- Modify:
  - `VidocqApplication.java`: package-private `static VidocqApplication inProcess(URI url, Runnable stop)`.
    `log()` returns the records the capture holds (ruling 3) and `isAlive()` is true until it stops.
  - `module-info.java`: `requires org.junit.platform.launcher; requires static jakarta.cdi;
    requires static io.vidocq.runtime.extensions.essentials.chappe; provides ...LauncherSessionListener with ...`.
  - `pom.xml`: the launcher, `jakarta.cdi-api` and the Chappe extension, all `provided`.
  - `META-INF/services/org.junit.platform.launcher.LauncherSessionListener`.
- Create: module `vidocq-runtime-integration-tests/vidocq-runtime-it-inprocess-test`, modelled on
  `vidocq-runtime-it-ravel-config`, with Cassini REST and Ravel Config.
  - Its application module `com.acme.inprocess` holds `GreetingService` (`@ApplicationScoped`),
    `@ConfigProperty(name = "acme.greeting")`, and `GreetingResource` on `/greeting`.
  - Its tests sit in package `com.acme.inprocess`.

**Interfaces:**
- Consumes:
  - `TestApplicationLayer.create(roots, merged, libraries)`, `openTo`, `activate`, `deactivate` and `close` (#1042).
  - `TestConfiguration.of`, `checkInProcess` (Task 3), `VidocqBootstrap.properties` (Task 1).
  - `ChappeMountPoint.instance().boundUrl("default")`.
- Roots:
  - The test root is the directory holding the class file, found through `getResource`.
  - The main root is its sibling `classes` when the test root is named `test-classes`; otherwise it is the first
    directory of `jdk.module.path` that holds a `module-info.class`.
  - The merge goes to `<parent of the test root>/vidocq-test-layer`. `libraries` is `List.of()` (ruling 1).
  - `openTo` is given the façade parent's unnamed module and the module of `VidocqTestExtension`.
- Start properties: `vidocq.launch.mode=test`, `vidocq.chappe.listener.default.host=127.0.0.1`,
  `vidocq.chappe.listener.default.port=0`, then the class's `properties` (they win).
- The test instance comes from `TestInstanceFactory`: `CDI.current().select(testClass).get()`. On an unsatisfied
  resolution the message is
  `<class> is not a bean of the application: Vauban generates the test beans of a package only next to a main bean of that package (_VaubanComponents). Put the test in the package of a bean, or use @VidocqIntegrationTest.`
- `launcherSessionClosed` stops the running application, closes every layer and restores the context class loader.
- A session opened inside a session (a test that runs fixtures through `LauncherFactory`) finds the façade already
  installed and reuses it; only the outermost `launcherSessionClosed` stops and closes.
- Dev services: their `vidocq.dev.provided.*` keys are system properties of the test JVM, so the application reads
  them through the system-properties source with nothing to add (spec §3). The IT does not start a dev service.

- [ ] **Step 1: Write the failing tests** in the IT module.
  - `InjectionTest`: `@Inject GreetingService`, `@Inject @ConfigProperty(name = "acme.greeting") String greeting`
    equal to the value in `vidocq.properties`, and `getClass().getClassLoader()` an instance of `VaubanClassLoader`.
  - `HttpTest`:
    - `application.get("/greeting").body()` equals `"hello"`;
    - `@VidocqUrl URI url` has `url.getPort() != 8080` and equals `application.url()`;
    - `application.log()` contains a line of the startup report (`Vidocq`), and nothing logged before the start.
  - `NotABeanTest` (in a package without a bean, run through `LauncherFactory` and a
    `SummaryGeneratingListener`, the way `VidocqIntegrationTestExtensionTest` runs its fixtures): the failure message starts with
    `com.acme.inprocess.lonely.LonelyTest is not a bean of the application`.
- [ ] **Step 2:** Run `-pl <it module> -am verify` with the scratch repository. Expected: the in-process tests fail,
  their fields `null` and the alias launching a process.
- [ ] **Step 3:** Implement the listener, the façade, the extension and `VidocqApplication.inProcess`. Delete the
  alias.
- [ ] **Step 4:** Run `-pl vidocq-runtime/vidocq-runtime-junit,<it module> -am verify`. Expected: green, and the
  services-file test of `vidocq-runtime-junit` is green as well.
- [ ] **Step 5:** Commit: `feat(junit): @VidocqTest boots the application in the test JVM, test instance a bean`

### Task 5: The lifecycle across classes

**Files:** the classes of Task 4. Tests in the IT module.

- [ ] **Step 1: Write the failing tests.**
  - Classes `SharedStartATest` and `SharedStartBTest`, same configuration: a `@Startup` observer of the application
    counts the starts, and both classes read `1`.
  - `OtherConfigurationTest` (`properties = "acme.greeting=bonjour"`) reads `bonjour`, and the counter reads a new
    start.
  - `PlainUnitTest`, with no annotation: `getClass().getClassLoader()` is not a `VaubanClassLoader`.
  - `IntegrationSideBySideIT` (`@VidocqIntegrationTest`) answers `/greeting` from its own JVM.
  - `BrokenStartTest`, run through `LauncherFactory`, with a required key missing: the failure's cause chain holds the
    `DeploymentException` of the start. A class run after it with a valid configuration passes.
- [ ] **Step 2:** Run them and see them fail. Expected: today every class restarts, or the order breaks the count.
- [ ] **Step 3:** Implement.
  - `InProcessApplications.ensure(TestConfiguration)` stops the previous application when the configuration changes
    (`shutdown()`, then `deactivate()`).
  - A failed start deactivates its layer and rethrows the failure as the `beforeAll` failure.
  - The listener sets `junit.jupiter.testclass.order.default=io.vidocq.runtime.junit.VidocqTestClassOrderer` only
    when it is absent (ruling 4).
- [ ] **Step 4:** Run the IT module and `vidocq-runtime-junit`. Expected: green, with the counts asserted.
- [ ] **Step 5:** Commit: `feat(junit): one start per configuration, shared across classes, stopped at session end`

### Task 6: The scaffolder, and the docs

**Files:**
- Modify: `ProjectScaffolder.buildHelloResourceTest`, `ProjectScaffolderFinishedProjectTest`, `CreateThenBuildIT`
  (`Tests run: 2`).
- Docs:
  - `testing.adoc`, rewritten: two sections, "In the test JVM: `@VidocqTest`" and "In a JVM of its own:
    `@VidocqIntegrationTest`". The note that called `@VidocqTest` an alias goes.
  - `migrating-from-quarkus.adoc`: `@QuarkusTest` maps to `@VidocqTest`, and "`@Inject` in the test" becomes "Yes".
    `@QuarkusIntegrationTest` maps to `@VidocqIntegrationTest`.
  - `migrating-from-spring-boot.adoc`: `@SpringBootTest` maps to `@VidocqTest`, `RANDOM_PORT` HTTP stays possible,
    and the "Injection into the test" paragraph goes.
  - `migrating-from/jakarta-ee-server.adoc`.
  - `whats-new.adoc`.
  - The comments of `vidocq-runtime-core` and of Chappe's main sources left by #1054: `@VidocqIntegrationTest` where
    they mean the out-of-process launch.

- [ ] **Step 1: Write the failing test.** `ProjectScaffolderFinishedProjectTest` expects:
  - `@VidocqTest\nclass HelloResourceTest {`
  - `@Inject\n    HelloResource resource;`
  - `assertEquals("Hello from Vidocq!", resource.hello())`
  - the HTTP method kept.
- [ ] **Step 2:** Run it and see it fail.
- [ ] **Step 3:** Change the template and `CreateThenBuildIT` (`Tests run: 2`). Write the docs.
- [ ] **Step 4:** Full build of what the branch changed (`-Pquality verify`), then the local SonarQube analysis.
  Expected: green, gate OK.
- [ ] **Step 5:** Commit: `feat(tooling): the first test injects the resource` and
  `docs(runtime): @VidocqTest in the test JVM, @VidocqIntegrationTest in its own`. Then push, open the PR as
  `[WIP]`, and report it ready once green.
