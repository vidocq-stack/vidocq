# `@InjectMock`: a Mockito mock in place of a bean, for one test

Date: 2026-12-12. Status: approved by the maintainer on 2026-12-12.
Decisions of the maintainer on 2026-12-12: Mockito (the zero-dependency rule is about what ships, a test library
never does); approach A, a table of instance overrides in the Vauban container (§1); a spike first (done, §Spike);
overrides off unless a test turns them on (§1).

## Intent

The in-process `@VidocqTest` (#1060) gives a test class the beans of the running application, but no way to replace
one. A test of a resource that calls a payment client, a mail sender or a clock has to reach the real one. The
Quarkus and Spring Boot migration pages list mocking as "None" today. Quarkus answers with `@InjectMock`, Spring Boot
with `@MockitoBean`: a field of the test class gets a Mockito mock, and the application uses that mock in place of
the bean for the duration of one test method.

```java
@VidocqTest
class OrderResourceTest {

    @InjectMock
    PaymentClient payments;

    @Test
    void refusedPaymentGivesA402(VidocqApplication application) {
        when(payments.charge(any())).thenReturn(Charge.REFUSED);

        assertEquals(402, application.post("/orders", "{}").status());
    }
}
```

## Goals

- `@InjectMock` on a field of a `@VidocqTest` class: before each test method the field holds a new Mockito mock,
  and every client proxy of that bean in the application delegates to it: the test instance's own `@Inject` fields,
  the application's beans, an HTTP request served on another thread.
- After the test method, passed or failed, the bean is the real one again. The next test, or the next class sharing
  the same application, sees no trace of the mock.
- Qualifiers on the field select the bean (`@InjectMock @Named("eu") PaymentClient`).
- The application is not restarted: the classes of one configuration keep sharing one start.
- A bean of a package the module does not export can be mocked (the spike did it, for an interface and a class).

## Non-goals

- `@InjectSpy` (a spy on the real instance). Same hook, later.
- A mock of a `@Dependent` or `@Singleton` bean: there is no client proxy to redirect. Quarkus refuses them too.
- Mocking under `@VidocqIntegrationTest` (another JVM) or under a bare `@VaubanTest`. The Vauban hook makes the second
  possible; wiring `vauban-junit` is not part of this work.
- Parallel test classes: `@VidocqTest` already warns that it does not run them in parallel.

## Anti-goals

- A restart per test or per set of mocks.
- Any cost in production: the hook lies on the hot path of every client proxy call (§1, performance).
- A mock that outlives its test, even when the test fails or a `@BeforeEach` throws.
- Reflection or a dynamic proxy in Vidocq code to build the mock: Mockito builds it, in the test JVM only.

## Constraints

- The Vauban change goes in its own pull request, with its own test under `vauban/` that reproduces the need without
  the runtime, and it passes the CDI TCK (AGENTS.md).
- Mockito reaches the test class path only through the new module, which is a test dependency of the application.
  The module takes `mockito-core` at `compile` scope: the dependency is justified in the pull request and named on
  the module's reference page. No other Vidocq module depends on Mockito.
- Java Modules: the new module has its `module-info.java`; Mockito 5 is the automatic module `org.mockito`
  (`Automatic-Module-Name`).
- Docs in the same pull request as the code.

## Spike (2026-12-12, thrown away)

On a copy of a generated project (`vidocq create`, published 0.6.0 snapshots), Mockito 5.20.0 as a test dependency,
a `@VidocqTest` class loaded from the application layer by the facade:

| Mocked type | Result |
|---|---|
| Interface of a package the module neither exports nor opens | Mock class `Greeter$MockitoMock$…` defined in module `fr.test.test`, in the layer; stubbing works |
| Class of that package | Inline mock: the class itself is instrumented, in the layer; stubbing works |
| The real bean next to the mock | Unchanged |

Mockito is loaded by the application class loader (unnamed module): nothing had to be added to the facade's
never-in-a-layer prefixes. The JDK printed its warning on the dynamic loading of the Byte Buddy agent (§3).

## Approaches

- **A. An override table in the Vauban container (chosen).** `ContextualInstance.get()`, which every client proxy of a
  managed bean calls on each call, returns the override when one is set for the bean. A small Vauban API sets and
  removes it. Works for every normal scope, needs no restart, and costs one read on the proxy's hot path.
- **B. Put the mock in the scope's context.** No Vauban change, but a `@RequestScoped` bean is created again at each
  request, and an `@ApplicationScoped` one already created would have to be evicted, then rebuilt after the test.
- **C. A CDI alternative chosen at build.** One more start per set of mocks: it loses the shared start.

## Design

### 1. Vauban: instance overrides (`[VAUBAN]` pull request)

A public interface in `vauban-api`, package `io.vidocq.vauban.api`, implemented by `VaubanBeanManager`:

```java
public interface InstanceOverrides {
    /**
     * The types an override of {@code bean} must be an instance of, all at once: the types its client proxies cast
     * their delegate to. The first is a class ({@code Object} when the proxy is an interface proxy), the others are
     * interfaces.
     */
    List<Class<?>> overridableTypes(Bean<?> bean);

    /** Client proxies of {@code bean} delegate to {@code instance} until the returned handle is closed. */
    Override override(Bean<?> bean, Object instance);

    interface Override extends AutoCloseable {
        @java.lang.Override
        void close();
    }
}
```

The caller reaches it with `CDI.current().getBeanManager() instanceof InstanceOverrides overrides`.

- **Rules.** `override` throws `IllegalArgumentException` for a bean of a pseudo-scope, for a bean of another
  container, and for an instance that is not an instance of every type of `overridableTypes(bean)`;
  `IllegalStateException` when the bean already has an override, and when overrides are off (below). Closing a handle
  twice does nothing.
- **`overridableTypes`** are what the bean's proxy casts its delegate to, computed by the code that picks the proxy
  (`InterceptorBeanWrapper.resolveProxyTargetClass`), never `Bean.getBeanClass()`: for a producer bean the proxied
  class is the produced type, for a synthetic bean its `SyntheticProxyTarget`, for a class with a final method the
  nearest class above it that can be extended; the `java.lang.reflect.Proxy` fallback and a synthetic bean on
  `Object` stand for several interfaces. A mock of the field's type would break a subclass proxy: a `GreeterBean`
  proxy casts to `GreeterBean`, and a mock of `Greeter` is not one. This is why the caller asks for the types.
- **What the override bypasses.** Interceptors and decorators live in the contextual instance (the intercepted
  subclass), so a mock answers without them: no `@Transactional`, `@RolesAllowed`, fault tolerance or metrics around
  it. Quarkus behaves the same; the docs say so. The scope's context is still asked whether it is active: a mocked
  `@RequestScoped` bean called outside a request throws `ContextNotActiveException`, as the real one does. (Calls
  of the designer, 2026-12-12.)
- **Where.** A map keyed by `BeanId` in `VaubanContainer`, read by `ContextualInstance.get()` before the context.
  Global to the container, not per thread: the application's virtual threads serving HTTP must see the override.
  Cleared when the container shuts down.
- **Off unless a test turns it on** (maintainer, 2026-12-12). A container allows overrides only when it is built with
  `VaubanContainerBuilder.instanceOverrides(true)` (for a container started through `SeContainerInitializer`, the
  property `io.vidocq.vauban.instanceOverrides` set to `true`). The flag is a `final` field of the container. The
  runtime's `VidocqBootstrap` passes it when its start properties (`StartProperties`) say
  `vauban.instance-overrides=true`, and the in-process `@VidocqTest` always puts that line in the properties it
  starts with. A deployed application never has it, so no code of it can swap a bean at run time. Off, `override`
  throws `IllegalStateException` naming the property. The runtime's part is a line of `VidocqBootstrap` and one of
  `InProcessApplications`; it goes in the third pull request, after the Vauban one.
- **Performance.** Off is the production case: the added cost is the read of that `final` field, next to the
  `container.beans.get(...)` lookup `ContextualInstance.get()` already does on each call. On, the table is read
  through a `volatile` field that is `null` while it is empty, so that a request already running on a virtual thread
  sees an override set after it started. Measured with `GeneratedCodeBenchmark.clientProxyCall` before and after;
  the figures go in Vauban's `BENCH.md`. A delta outside the run's error margin, off, sends the pull request back.
- **Coverage of the proxy kinds.** Every proxy that `InterceptorBeanWrapper` builds (generated by the APT, frozen,
  built at run time, interface or subclass) takes a `ContextualInstance`. The builder checks producer method and
  synthetic beans of a normal scope with a test each, and documents any kind the hook does not reach.
- **Tests, under `vauban/`.** An `@ApplicationScoped` and a `@RequestScoped` bean overridden and seen through an
  injected proxy; seen from another thread; restored on close; a `@Dependent` bean refused; an instance of the wrong
  type refused; a second override refused; a producer method bean and a synthetic bean.

### 2. Runtime: `vidocq-runtime-junit-mockito` (`[RUNTIME] [DOCS]` pull request, after the Vauban one is merged)

New module `vidocq-runtime/vidocq-runtime-junit-mockito`, artifact `io.vidocq.runtime:vidocq-runtime-junit-mockito`,
Java module `io.vidocq.runtime.junit.mockito`, in the runtime BOM. It requires `io.vidocq.runtime.junit`,
`io.vidocq.vauban.api`, `jakarta.cdi`, `org.mockito`, `org.junit.jupiter.api`.

- **`@InjectMock`** (`io.vidocq.runtime.junit.mockito.InjectMock`, target `FIELD`, runtime retention), meta-annotated
  with `@ExtendWith(InjectMockExtension.class)`: JUnit registers the extension from the field annotation, so the user
  adds the dependency and the annotation, nothing else.
- **Before each test** (`BeforeEachCallback`), for each `@InjectMock` field of the test instance and of its enclosing
  instances: resolve the bean from the field's type and qualifiers (`BeanManager.getBeans` + `resolve`), create
  `Mockito.mock(types.getFirst(), withSettings().extraInterfaces(rest))` from `overrides.overridableTypes(bean)`, set
  the override, assign the field.
- **After each test** (`AfterEachCallback`, and in a `finally` of the before step when a later field fails): close
  every handle, in reverse order.
- **Failures, each naming the field:** not a `@VidocqTest` class (no running application), no bean or an ambiguous
  bean for the field, a bean of a pseudo-scope ("@InjectMock needs a normal-scoped bean; X is @Dependent"), a field
  type the mock cannot be assigned to, an application started without `vauban.instance-overrides`.
- **The agent warning.** The reference page shows Mockito's own fix (its jar as a `-javaagent` in Surefire's
  `argLine`, through `dependency:properties`). The module does not hide the warning itself.

### 3. Docs

- `testing.adoc`: a "Mocking a bean" section (the example above, the rules, the limits), and the `@InjectMock` line
  in the table of what `@VidocqTest` offers.
- The Quarkus and Spring Boot migration pages: `@InjectMock` and `@MockitoBean` map to `@InjectMock`.
- The module's reference page, with the Mockito dependency named and justified.
- `whats-new.adoc`; Vauban's reference page for `InstanceOverrides`.
- The runtime IT `vidocq-runtime-it-inprocess-test` gains `@InjectMock` tests: an `@ApplicationScoped` bean mocked and
  seen through HTTP; the next test sees the real bean; a `@RequestScoped` bean; a bean of a non-exported package; a
  `@Dependent` bean refused with its message.

## Pull requests

1. This design (`[RUNTIME] [DOCS]`).
2. `[VAUBAN] feat(core): instance overrides behind the client proxies`, with the benchmark entry.
3. `[RUNTIME] [BOM] [DOCS] feat(junit): @InjectMock with Mockito`, once the second is merged.

## Left to the builder

- The exact name of the handle type and of the module's package, if a clash shows.
- Whether `@InjectMock` fields of `@Nested` enclosing instances need anything more than the walk above.
- The Mockito version: the latest 5.x at the time, pinned in the runtime BOM.
