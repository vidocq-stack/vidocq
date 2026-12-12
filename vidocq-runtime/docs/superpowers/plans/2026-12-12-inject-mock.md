# `@InjectMock` Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A `@InjectMock` field of a `@VidocqTest` class holds a Mockito mock that every client proxy of the bean
delegates to, for one test method, without restarting the application.

**Architecture:** Two pull requests. Part A (`[VAUBAN]`): an instance override table in the Vauban container, read by
`ContextualInstance.get()`, behind the public `io.vidocq.vauban.api.InstanceOverrides` and off unless the container
is built with it. Part B (`[RUNTIME] [BOM] [DOCS]`, starts once Part A is merged and its snapshot published): the
runtime turns overrides on for the in-process `@VidocqTest`, and the new module `vidocq-runtime-junit-mockito`
provides `@InjectMock`.

**Tech Stack:** Java 25, Java Modules, CDI 4.1 (Vauban), JUnit Jupiter 6, Mockito 5.20.0, JMH (`vauban-bench`).

**Spec:** `vidocq-runtime/docs/superpowers/specs/2026-12-12-inject-mock-design.md` (PR #1065).

## Global Constraints

- The Vauban change goes in its own pull request, with its own test under `vauban/`, and passes the CDI TCK.
- Mockito is a dependency of `vidocq-runtime-junit-mockito` only, at `compile` scope, justified in the pull request
  and named on the module's reference page.
- Overrides are off unless the container is built with `instanceOverrides(true)` (or the `SeContainerInitializer`
  property `io.vidocq.vauban.instanceOverrides` = `true`); the runtime turns them on when `StartProperties` says
  `vauban.instance-overrides=true`, which only the in-process `@VidocqTest` sets.
- Off, the cost on `GeneratedCodeBenchmark.clientProxyCall` stays inside the run's error margin.
- English everywhere; licence headers copied byte for byte from a sibling file; `git commit -S -s`.
- Docs in the same pull request as the code. Sonar: 0 new issue, new coverage ≥ 80 %.
- Never install into `~/.m2`: build with `-Dmaven.repo.local=<scratch>/m2 -Dmaven.repo.local.tail=$HOME/.m2/repository`.

## Review Focus

1. An override set while an HTTP request is already running on another virtual thread: that request's next proxy
   call sees the mock (Task 2, `anOverrideIsSeenFromAnotherThread`).
2. A test that fails, or a `@BeforeEach` that throws after the mocks are set: the next test sees the real bean
   (Task 5, `aFailedTestLeavesTheRealBean`).
3. A mocked `@RequestScoped` bean called outside a request: `ContextNotActiveException`, as without the mock
   (Task 2, `aRequestScopedOverrideNeedsAnActiveRequest`).
4. Two `@InjectMock` fields, the second failing (pseudo-scope): the first is removed before the failure is reported
   (Task 5, `aFailingFieldRemovesTheMocksSetBeforeIt`).
5. A container closed with an override still set: the next container of the same JVM starts with none (Task 2,
   `aNewContainerStartsWithoutOverrides`).

---

## Part A: `[VAUBAN] feat(core): instance overrides behind the client proxies`

Branch `feat/vauban-instance-overrides` from `origin/main`, worktree `vidocq/feat/vauban-instance-overrides`.
Vauban root: `vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban` (`$V` below).

### Task 1: The API and the gate

**Files:**
- Create: `$V/vauban-api/src/main/java/io/vidocq/vauban/api/InstanceOverrides.java`
- Modify: `$V/vauban-core/src/main/java/io/vidocq/vauban/core/container/VaubanContainerBuilder.java` (next to
  `strictScannedDiscovery`, line 180)
- Modify: `$V/vauban-core/src/main/java/io/vidocq/vauban/core/container/VaubanSeContainerInitializer.java:141-165`
- Modify: `$V/vauban-core/src/main/java/io/vidocq/vauban/core/container/VaubanContainer.java`,
  `VaubanBeanManager.java`
- Test: `$V/vauban-core/src/test/java/io/vidocq/vauban/core/container/InstanceOverridesTest.java`

**Interfaces:**
- Produces: `public interface InstanceOverrides { List<Class<?>> overridableTypes(Bean<?> bean); Override override(Bean<?> bean, Object instance); interface Override extends AutoCloseable { @java.lang.Override void close(); } }`
- Produces: `public VaubanContainerBuilder instanceOverrides(boolean allowed)`; constant
  `VaubanSeContainerInitializer.INSTANCE_OVERRIDES = "io.vidocq.vauban.instanceOverrides"` (value `true` or
  `"true"`).
- Produces: `VaubanBeanManager implements InstanceOverrides`.

- [ ] **Step 1: Write the failing tests** in `InstanceOverridesTest`, each starting a container with
  `VaubanContainer.builder().addBeanClass(...)` as `BridgeMethodClientProxyTest.start` does:
  - `theBeanManagerOffersOverrides`: `assertInstanceOf(InstanceOverrides.class, container.getBeanManager())`.
  - `overridesAreOffByDefault`: `override(bean, instance)` throws `IllegalStateException` whose message contains
    `instanceOverrides`.
  - `theInitializerPropertyTurnsThemOn`: a container from `new VaubanSeContainerInitializer().addProperty("io.vidocq.vauban.instanceOverrides", true)`
    accepts an override.
- [ ] **Step 2: Run** `./mvnw -o -q -pl $V/vauban-core -am -Dtest=InstanceOverridesTest -Dsurefire.failIfNoSpecifiedTests=false verify`
  Expected: compilation failure (`InstanceOverrides` not found).
- [ ] **Step 3: Implement** the interface (Javadoc from spec §1), the builder flag stored in a `final boolean` of
  `VaubanContainer`, the initializer reading the property, and `VaubanBeanManager.override` throwing
  `IllegalStateException("instance overrides are off in this container: build it with instanceOverrides(true) or set io.vidocq.vauban.instanceOverrides")`
  when off. `overridableTypes` may return a placeholder until Task 2. Add `instanceOverrides` to the
  `DeploymentFingerprint` string at `VaubanContainerBuilder.java:1323` only if a frozen record must differ (it must
  not: the flag changes no class; leave it out and say so in a comment).
- [ ] **Step 4: Run** the same command. Expected: `Tests run: 3, Failures: 0, Errors: 0`.
- [ ] **Step 5: Commit** `feat(core): InstanceOverrides, off unless the container is built with it`.

### Task 2: The override behind the client proxies

**Files:**
- Modify: `$V/vauban-core/src/main/java/io/vidocq/vauban/core/container/ContextualInstance.java:58-74`
- Modify: `VaubanContainer.java` (the table), `VaubanBeanManager.java` (`override`, `overridableTypes`),
  `InterceptorBeanWrapper.java` (expose the proxied types; `resolveProxyTargetClass` at line 802, the interface set
  of `interfaceProxy` at lines 420-446)
- Test: `InstanceOverridesTest.java` (same file)

**Interfaces:**
- Consumes: Task 1.
- Produces: `VaubanContainer`: `volatile Map<BeanId, Object> overrides` (`null` while empty), read by
  `ContextualInstance.get()`.

- [ ] **Step 1: Write the failing tests** (containers built with `instanceOverrides(true)`; a bean `Clock`
  `@ApplicationScoped` with `long now()` returning 42, an interface `Greeter` implemented by an `@ApplicationScoped`
  `GreeterBean`, a `@RequestScoped` `Visit`, a `@Dependent` `Tool`, a producer method of an `@ApplicationScoped`
  `Supplier<String>` and a synthetic `@ApplicationScoped` bean added by a test `BuildCompatibleExtension`):
  - `anApplicationScopedOverrideIsSeenThroughAnInjectedProxy`: a bean injecting `Clock` reads 7 while a subclass of
    `Clock` returning 7 is set; 42 after `close()`.
  - `theOverridableTypesOfASubclassProxyStartWithTheProxiedClass`: for `GreeterBean`,
    `overridableTypes(bean).getFirst() == GreeterBean.class`.
  - `theOverridableTypesOfAProducedInterfaceAreItsInterfaces`: for the producer bean, `getFirst() == Object.class`
    and the list contains `Supplier.class`.
  - `aSyntheticBeanCanBeOverridden`: the synthetic bean's proxy answers from the override.
  - `aRequestScopedOverrideNeedsAnActiveRequest`: inside `RequestContextController.activate()` the override answers;
    outside, the call throws `ContextNotActiveException`.
  - `anOverrideIsSeenFromAnotherThread`: a virtual thread started before `override` calls the proxy after it and
    reads the override.
  - `aPseudoScopedBeanIsRefused`: `override(toolBean, ...)` throws `IllegalArgumentException` containing `Dependent`.
  - `anInstanceOfTheWrongTypeIsRefused`: `override(clockBean, "text")` throws `IllegalArgumentException` naming
    `Clock`.
  - `aSecondOverrideIsRefused`: `IllegalStateException`; closing the first then setting again works.
  - `closingTwiceDoesNothing`.
  - `aNewContainerStartsWithoutOverrides`: close a container with an override set, start a new one, the real bean
    answers.
  - `aBeanOfAnotherContainerIsRefused`: `IllegalArgumentException`.
- [ ] **Step 2: Run** `-Dtest=InstanceOverridesTest`. Expected: the new tests fail (the proxy returns the real
  instance).
- [ ] **Step 3: Implement.** In `ContextualInstance.get()`, after the `ctx == null` check: if `!ctx.isActive()` throw
  `ContextNotActiveException` (same message style), then, when `container.overridesAllowed` and
  `container.overrides != null`, return `container.overrides.get(currentBean.descriptor().id())` if present.
  Overrides are a copy-on-write `Map.copyOf` swapped under the container's lock; `null` when empty. The types come
  from the code that picks the proxy: the class `resolveProxyTargetClass(bean)` for a subclass proxy (`Object` first
  for an interface proxy), then the interfaces the proxy implements. Validate the instance against every type.
  Clear the table in the container's shutdown.
- [ ] **Step 4: Run** `-Dtest=InstanceOverridesTest`. Expected: `Tests run: 15, Failures: 0`.
- [ ] **Step 5: Run** the module: `./mvnw -o -pl $V/vauban-core -am verify`. Expected: `BUILD SUCCESS`, the
  previous test count plus 15.
- [ ] **Step 6: Commit** `feat(core): client proxies delegate to an instance override`.

### Task 3: Benchmark, TCK, docs

**Files:**
- Modify: `$V/BENCH.md` (new entry `BENCH-20261212-01`, via the `/log-bench` skill)
- Modify: `$V/docs/en/modules/ROOT/pages/reference.adoc` (section "Instance overrides"), `whats-new.adoc`
- Modify: `$V/BUG.md` only if a bug shows.

- [ ] **Step 1: Measure before** on `origin/main`: build `vauban-bench`, run
  `java -jar vauban-bench/target/benchmarks.jar GeneratedCodeBenchmark.clientProxyCall -f 3 -wi 5 -i 5 -w 2s -r 3s`.
  Keep the score and error.
- [ ] **Step 2: Measure after** on the branch, same command. Expected: |after − before| within the larger error.
  Otherwise: stop, record both runs, rethink the read (Spec §1, performance).
- [ ] **Step 3: Record** both runs in `BENCH.md` (date, hardware, JVM, command, raw results, delta).
- [ ] **Step 4: Run the CDI TCK**: `cd $V && ./run-tck.sh` on a private repository. Expected: same pass count as
  `main` (read it from the last nightly or a run on `origin/main`).
- [ ] **Step 5: Docs**: reference section (what it is for, the gate, the rules of §1, what an override bypasses),
  `whats-new` bullet.
- [ ] **Step 6: Commit** `docs(vauban): instance overrides`; Sonar branch analysis, 0 new issue; push; open the
  pull request `[VAUBAN] feat(core): instance overrides behind the client proxies`; report ready.

---

## Part B: `[RUNTIME] [BOM] [DOCS] feat(junit): @InjectMock with Mockito`

Starts after Part A is merged and `vauban-api` with `InstanceOverrides` is on `maven.vidocq.dev`. Branch
`feat/inject-mock` from `origin/main`.

### Task 4: The runtime turns overrides on for `@VidocqTest`

**Files:**
- Modify: `vidocq-runtime/vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/VidocqBootstrap.java:387`
- Modify: `vidocq-runtime/vidocq-runtime-junit/src/main/java/io/vidocq/runtime/junit/InProcessApplications.java:146-151`
- Test: `vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-it-inprocess-test/src/test/java/com/acme/inprocess/OverridesOnTest.java`
- Test: a `VidocqBootstrap` unit test next to the existing ones in `vidocq-runtime-core` (`bootWithoutTheStartPropertyHasOverridesOff`)

**Interfaces:**
- Produces: start property `vauban.instance-overrides`; `InProcessApplications` puts `vauban.instance-overrides=true`
  before `configuration.asMap()`, so a test configuration cannot turn it off by accident but can by intent
  (`properties = "vauban.instance-overrides=false"`).

- [ ] **Step 1: Write the failing tests**: `OverridesOnTest` (`@VidocqTest`, injects `BeanManager`, asserts
  `override` on `GreetingService`'s bean does not throw and is closed); the bootstrap test asserts a container booted
  without the property refuses an override.
- [ ] **Step 2: Run** `-pl vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-it-inprocess-test -am verify -Dtest=OverridesOnTest -Dsurefire.failIfNoSpecifiedTests=false`.
  Expected: FAIL, `IllegalStateException ... instance overrides are off`.
- [ ] **Step 3: Implement**: `builder.instanceOverrides("true".equals(StartProperties.current().get("vauban.instance-overrides")))`;
  the `InProcessApplications` line.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `feat(runtime): the in-process @VidocqTest allows instance overrides`.

### Task 5: `vidocq-runtime-junit-mockito`

**Files:**
- Create: `vidocq-runtime/vidocq-runtime-junit-mockito/pom.xml` (copy the shape of `vidocq-runtime-junit/pom.xml`),
  `src/main/java/module-info.java`, `src/main/java/io/vidocq/runtime/junit/mockito/InjectMock.java`,
  `InjectMockExtension.java`
- Modify: `vidocq-runtime/pom.xml:59` (module), `vidocq-runtime/pom.xml:540` (dependency management), 
  `vidocq-runtime/vidocq-runtime-bom/pom.xml:405` (BOM entry next to `vidocq-runtime-junit`), Mockito 5.20.0 in the
  runtime's dependency management.
- Test: `vidocq-runtime-it-inprocess-test`: `pom.xml` (test dependency), `InjectMockTest.java`,
  `InjectMockRefusedTest.java`, `src/main/java/com/acme/inprocess/internal/` (a non-exported package: `Clock`
  `@ApplicationScoped`, `Visits` `@RequestScoped`, `Tool` `@Dependent`), a `GreetingResource` path using `Clock`.

**Interfaces:**
- Consumes: Task 4; `InstanceOverrides` (Part A).
- Produces: `@Target(FIELD) @Retention(RUNTIME) @ExtendWith(InjectMockExtension.class) public @interface InjectMock`;
  `final class InjectMockExtension implements BeforeEachCallback, AfterEachCallback`; module
  `io.vidocq.runtime.junit.mockito` (exports `io.vidocq.runtime.junit.mockito`; requires `io.vidocq.runtime.junit`,
  `io.vidocq.vauban.api`, `jakarta.cdi`, `org.mockito`, `org.junit.jupiter.api`).

- [ ] **Step 1: Write the failing tests** (`@VidocqTest`):
  - `InjectMockTest.theMockAnswersThroughHttp`: `@InjectMock GreetingService greetings`, stub `greet("x")` to
    `"mocked"`, `GET /greeting?name=x` returns `mocked`.
  - `InjectMockTest.theTestsOwnInjectionSeesTheMock`: an `@Inject GreetingService` field answers from the mock.
  - `InjectMockTest.theNextTestSeesTheRealBean`, run after the first (`@TestMethodOrder`), real answer.
  - `InjectMockTest.aBeanOfANonExportedPackageIsMocked`: `@InjectMock Clock`.
  - `InjectMockTest.aRequestScopedBeanIsMockedForTheRequest`: `@InjectMock Visits`, through HTTP.
  - `InjectMockTest.aFailedTestLeavesTheRealBean`: run through the JUnit Platform `EngineTestKit` on a nested fixture
    class that stubs then fails; afterwards the real bean answers.
  - `InjectMockRefusedTest.aDependentBeanIsRefused` (via `EngineTestKit` on a fixture): the failure message contains
    `@InjectMock needs a normal-scoped bean` and the field name.
  - `InjectMockRefusedTest.aFailingFieldRemovesTheMocksSetBeforeIt`: fixture with `@InjectMock GreetingService` then
    `@InjectMock Tool`; afterwards the real `GreetingService` answers.
  - `InjectMockRefusedTest.anUnsatisfiedFieldIsNamed`: no bean of the field's type; the message names the field.
- [ ] **Step 2: Run** the IT module. Expected: compilation failure (`InjectMock` not found).
- [ ] **Step 3: Implement**: before each test, walk the fields of the test instance and of its enclosing instances
  (`ExtensionContext.getRequiredTestInstances().getAllInstances()`), resolve the bean with
  `BeanManager.getBeans(field.getGenericType(), qualifiers)` + `resolve`, create
  `Mockito.mock(types.getFirst(), withSettings().extraInterfaces(rest))`, `override`, set the field; keep the handles
  in the `ExtensionContext.Store`; on any failure close the handles already set, in reverse order, then rethrow with
  the field named. After each test close them all, in reverse order. Add `org.mockito.`, `net.bytebuddy.`,
  `org.objenesis.` to `TestLayerFacade.NEVER_IN_A_LAYER` only if a test shows Mockito loaded from a layer.
- [ ] **Step 4: Run** the IT module. Expected: every `InjectMock*` test passes, and the previous 23 tests too.
- [ ] **Step 5: Commit** `feat(junit): @InjectMock with Mockito`.

### Task 6: Docs and quality

**Files:**
- Modify: `vidocq-runtime/docs/en/modules/ROOT/pages/testing.adoc` ("Mocking a bean"), `migrating-from-quarkus.adoc`
  and `migrating-from-spring-boot.adoc` (mocking row: `@InjectMock`, `@MockitoBean`/`@MockBean` → `@InjectMock`),
  `whats-new.adoc`, `reference.adoc` (module list)
- Create: `vidocq-runtime/docs/en/modules/ROOT/pages/modules/vidocq-runtime-junit-mockito.adoc` (Getting started
  dependency, rules, limits: no interceptors around a mock, normal scopes only, the agent warning and Mockito's
  `-javaagent` `argLine` fix, the Mockito dependency named and justified), its line in the `nav.adoc`
- Modify: `vidocq-runtime/vidocq-runtime-coverage/pom.xml` (the new module at `compile` scope)

- [ ] **Step 1: Write the docs** above; the example of spec §Intent.
- [ ] **Step 2: Run** `./mvnw -ntp -Pquality,errorprone -Dgib.disable=true -pl vidocq-runtime/vidocq-runtime-junit-mockito,vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-it-inprocess-test,vidocq-runtime/vidocq-runtime-core -am verify`
  Expected: `BUILD SUCCESS`, no Error Prone warning.
- [ ] **Step 3: Coverage and Sonar**: aggregate (`-pl vidocq-runtime/vidocq-runtime-coverage -am -DskipTests`),
  changed-line coverage ≥ 80 %; local Sonar branch analysis, 0 new issue.
- [ ] **Step 4: Commit** `docs(runtime): @InjectMock`; push; open the pull request
  `[RUNTIME] [BOM] [DOCS] feat(junit): @InjectMock with Mockito` naming the Mockito dependency and why; report ready.
