# PLAN.md — Huygens, Jakarta Concurrency 3.1

Design of record of the Huygens brick. Written 2026-12-25 at plan time, before any code.
Everything marked **(to validate)** needs the maintainer's sign-off before code; everything marked
**(to verify)** is a fact still to be checked against the spec or the TCK sources.

> Christiaan Huygens (1629–1695) built the pendulum clock (*Horologium Oscillatorium*, 1673):
> precise timekeeping, and oscillation regulated from outside the swinging body. Huygens brings
> the same idea to the platform: execution is managed and scheduled by the container, and the
> context of the submitting thread travels with the task — the application never winds its own
> clock.

Tracked in [vidocq#72](https://codefloe.com/Vidocq/vidocq/issues/72) (umbrella
[vidocq#67](https://codefloe.com/Vidocq/vidocq/issues/67)); target release 1.1.0 (Web Profile
part 1, S2 2027) per `vidocq-runtime/ROADMAP.md` and `vidocq-runtime/WEB-PROFILE.md`. The name
`huygens` comes from the RFC "Vidocq monorepo, incubator and VCU" (2026-11-17), recorded in
`MONOREPO.md` §11 of the workspace.

## 1. Goal and non-goals

**Goal.** Implement **Jakarta Concurrency 3.1** (Jakarta EE 11), the API
`jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-api:3.1.1`
**(verified 2026-12-25 against the jar in the local M2)**, Java module `jakarta.concurrency`,
packages `jakarta.enterprise.concurrent` and `jakarta.enterprise.concurrent.spi`; the API module
`requires jakarta.cdi` and `jakarta.interceptor`:

| Spec area | Content (class list verified 2026-12-25 against the 3.1.1 API jar) |
|---|---|
| Managed executors | `ManagedExecutorService`, `ManagedScheduledExecutorService`, `ManagedThreadFactory`, `ManageableThread`, the utility `ManagedExecutors`, the `*Definition` annotations (`@ManagedExecutorDefinition`, `@ManagedScheduledExecutorDefinition`, `@ManagedThreadFactoryDefinition`, `@ContextServiceDefinition`) |
| Context propagation | `ContextService`, contextual proxies, and the **spec's own container-neutral SPI** `jakarta.enterprise.concurrent.spi`: `ThreadContextProvider` / `ThreadContextSnapshot` / `ThreadContextRestorer` (capture at submission, `begin()`/`endContext()` around execution, cleared contexts) |
| Scheduling | `Trigger`, `LastExecution`, `CronTrigger`, `ZonedTrigger`, `@Schedule` and scheduled `@Asynchronous` methods **(to verify how much of this Web Profile 11 mandates)** |
| Annotations | `@Asynchronous` (an `@InterceptorBinding` whose `executor()` attribute names a JNDI-managed executor), `@ManagedTask`/`ManagedTaskListener`, `AbortedException`, `SkippedException` |
| CDI integration | the default managed executors, thread factories and `ContextService` as injectable CDI beans **(to verify the exact injection rules in the spec document)** |
| JNDI | the default resources bound at `java:comp/DefaultManagedExecutorService` and sibling names **(to verify the exact names in the spec document)** |

**Corrected on 2026-12-25 after reading the 3.1.1 API jar:** there is **no `@MaxConcurrency`**
in Concurrency 3.1 (an earlier draft of this plan, and blog posts about EE 11, mentioned it —
it is not in the API); and the context-propagation SPI is **the spec's own**
(`jakarta.enterprise.concurrent.spi`), not a Vidocq-invented one. Both corrections change
§3 below.

**Non-goals.** Not an EJB container. No certification claim from a local TCK run (workspace
rule). No dependency on any container implementation. No application-server-specific integration
beyond the container-neutral SPI of §3.

## 2. Where Huygens sits

```
application ── jakarta.enterprise.concurrent API (jakarta.concurrency, compile)
     │
 huygens-core ─ managed executors, scheduling, context snapshot/restorer    (this brick)
     │   application around the spec SPI `jakarta.enterprise.concurrent.spi`
     │   provided APIs: CDI 4.1, Transactions 2.0, Annotation 3.0 **(to verify)**
     ▼
 container adapters: huygens-cdi-vauban (a `ThreadContextProvider` for the CDI contexts, on Vauban)
     │
 container: Vauban (CDI) + Mansart (Transactions) + Kerckhoffs (Security)
            ← the Vidocq runtime extension assembles (later milestone)
```

Per the ecosystem rule, Huygens depends on **APIs only**. It never depends on Vauban, Mansart,
Kerckhoffs or Foy implementations: its Vidocq runtime extension picks them. The spec API reaches
applications transitively (`huygens-core` → compile `jakarta.enterprise.concurrent-api`, an
upstream Jakarta jar that carries its own `module-info` — no repackaging, unlike the MicroProfile
APIs); every other API is `provided` in the POM.

## 3. The structuring questions

### Q1. Context propagation through the spec's own SPI (recommended: A)

The heart of the spec is capturing the submitting thread's context and activating it on the
execution thread. Activating a CDI *request* context on another thread is container-internal:
it cannot be done through the CDI API alone. **Concurrency 3.1 already defines the neutral
contract for this**: `jakarta.enterprise.concurrent.spi.ThreadContextProvider`
(`currentContext(props)` / `clearedContext(props)`), `ThreadContextSnapshot` (`begin()`) and
`ThreadContextRestorer` (`endContext()`, exactly once, on the same thread, in reverse order).
The product provider discovers the `ThreadContextProvider` implementations
**(to verify the discovery mechanism — ServiceLoader — in the spec document)**.

| Option | What | For | Against |
|---|---|---|---|
| **A. Adapters implement the spec SPI** | `huygens-core` runs the executors and applies the snapshots/restorers of every discovered `ThreadContextProvider`; `huygens-cdi-vauban` *provides* a `ThreadContextProvider` for the CDI contexts; other containers provide their own | Respects "a brick depends on APIs; the extension assembles"; no Vidocq-invented SPI to design and defend; the engine-adapter exception is documented (`tassis-cdi-vauban`, `cassini-chappe`); Open Liberty / Weld runs stay possible | One more module; the discovery mechanism must be matched exactly |
| **B. APIs only** | capture through `CDI.current()`, JNDI, `TransactionManager` | No adapter module | Cannot activate a request context on a foreign thread; the TCK context-propagation tests stay red |
| **C. Depend on Vauban directly** | `huygens-core` calls Vauban internals | Simplest code | Violates the brick rule; no other container can run the brick |

**Recommendation: A.** The adapter lives in `huygens-cdi-vauban` and implements the **spec's**
SPI, not a Vidocq one.

### Q2. Virtual threads as the default execution (recommended: yes)

Concurrency 3.1 supports virtual threads **(to verify the exact support in the spec document)**,
and the ecosystem rule is "Virtual Threads everywhere for I/O". **Recommendation: yes** — the
default `ManagedExecutorService` runs on `Executors.newVirtualThreadPerTaskExecutor()` and
`ManagedThreadFactory` offers a virtual-thread factory whose threads implement `ManageableThread`
(the 3.1 `isShutdown()` contract). No platform-thread pool without a documented reason. Pinning
risks (synchronized blocks, native frames) go through the workspace `virtual-threads-reviewer`
agent review.

### Q3. JNDI binding: now or with the runtime extension (recommended: later)

The spec binds the default resources in JNDI. Vidocq already has the runtime naming extension
(`vidocq#297`, `vidocq.naming.*`). **Recommendation: later** — the first milestones expose the
resources as injectable CDI beans (the 3.1 way); the JNDI names are bound when the Vidocq runtime
extension of Huygens is written, on the naming extension. **(to validate)**

### Q4. Build-time CDI wiring before the runtime extension exists (recommended: huygens-cdi-vauban)

`@Asynchronous`, the scheduled methods and the injectable default beans are CDI wiring. Vauban's
build compatible extension rules apply (guide: `docs/writing-a-build-compatible-extension.md`):
beans added through `ContainerCustomizer`/`addHostBean`, never `addBeanClass`; data in
parameters, never in fields; annotations added, never removed; environment checks in an observer
of `Startup` that throws `DeploymentException`; every interface registered as a synthetic bean of
a normal scope listed in `@io.vidocq.vauban.api.ClientProxies`. **Recommendation:** until the
Vidocq runtime extension of Huygens exists, this wiring lives in `huygens-cdi-vauban`, compiled
with `vauban-processor` (precedent: `tassis-cdi-vauban`), and moves to the runtime extension's
`-codegen` bundle when that extension is written. **(to validate)**

## 4. Java Modules layout

| Module | Artifact | Content | Scaffold |
|---|---|---|---|
| `io.vidocq.huygens.core` | `huygens-core` | `ManagedExecutorService`, `ManagedScheduledExecutorService`, `ManagedThreadFactory`, `ContextService`, `Trigger`/`CronTrigger`/`ZonedTrigger`, the `@Asynchronous` interceptor logic, the snapshot/restorer machinery around the spec SPI `jakarta.enterprise.concurrent.spi`. `requires transitive jakarta.concurrency`. No dependency on any container. | H0 |
| `io.vidocq.huygens.cdi.vauban` | `huygens-cdi-vauban` | A `ThreadContextProvider` for the CDI contexts + the build compatible extension (default beans, interceptors, definition annotations). Compiled with `vauban-processor`. | H2 |
| `io.vidocq.huygens.transactions` | `huygens-transactions` | The `Transaction` context provider over the standard `jakarta.transaction` API (the `TransactionManager` looked up as a CDI bean). APIs only; `requires jakarta.transaction` non-static so the provider never enters a ServiceLoader scan without the API. | H6 |
| `io.vidocq.huygens.security` | `huygens-security` | The `Security` context provider over kerckhoffs-api's `CallerContext` SPI (engine-adapter exception, provided). `requires io.vidocq.kerckhoffs.api` non-static, same scan-safety reason. | H6 |
| `io.vidocq.huygens.tck` | `huygens-tck` | The official TCK runner, behind the `tck` profile | H7 |

Every module has its own `module-info.java`, minimal `exports`, no unjustified `opens`.

## 5. Ecosystem friction points

- **Zero external dependency for what ships**: virtual threads are JDK 25; the cron trigger is
  parsed by our own code, no third-party library.
- **Mandatory TDD**: every milestone below starts from a failing test or TCK scenario.
- **Incubator rules**: `vidocq-incubator/vidocq-components-jakartaee/huygens/`, module of the
  `vidocq-incubator-jakartaee` grouping POM, entry `{ "tag": "HUYGENS", …, "level": "incubator" }`
  in `components.json`, never in the BOM, release builds with `-P '!incubator'`. An incubator
  module lives on `main`, never on a long-lived branch.
- **Traceability**: `BUG.md` and `BENCH.md` from the scaffold; a bug id is unique across the
  monorepo (`check-bug-ids.py`); every performance figure goes to `BENCH.md`.
- **English-only**: code, Javadoc, comments and every Markdown file.

## 6. TCK plan

The official **Jakarta Concurrency 3.1 TCK** (EE4J Concurrency project,
`github.com/jakartaee/concurrency`) **(to verify: standalone distribution, runner shape, whether
it needs an Arquillian container adapter like the other runners)**. It runs behind the `tck`
profile / a `run-official-tck-concurrency-3.1.sh` script, never in a pull request; the `TCK
nightly` workflow is dispatched on the branch with the `HUYGENS` tag. Results are recorded in
`huygens/TCK.md`; a local run is not a certification claim. Before any TCK run, read
`TESTING-AND-REPORTING.md` of `Vidocq/governance`.

## 7. Milestones (TDD: test or TCK scenario first, then code)

| Milestone | Content | Test first |
|---|---|---|
| **H0** | Scaffold: folder, POMs, `module-info.java`, grouping POM module, `components.json` entry, `AGENTS.md`/`README.md`/`BUG.md`/`BENCH.md` skeletons, this PLAN | the reactor builds |
| **H1** | `ManagedExecutorService` on virtual threads: submit/execute/invokeAll/invokeAny, lifecycle, rejection | unit tests of the executor contract |
| **H2** | `ContextService` + the snapshot/restorer machinery around the spec SPI + `huygens-cdi-vauban`: a `ThreadContextProvider` for the CDI contexts (application, session, request) | propagation tests on Vauban, red without the adapter |
| **H3** | `ManagedScheduledExecutorService`, `Trigger`/`CronTrigger`/`ZonedTrigger`, `LastExecution`, `@Schedule` | scheduling tests with virtual-time-friendly assertions |
| **H4** | CDI integration: `@Asynchronous`, injectable default beans, `*Definition` annotations, build compatible extension per Q4 | Vauban deployment tests, frozen-extension run |
| **H5** | `ManagedThreadFactory` (virtual-thread factory); JNDI default names via the runtime naming extension (Q3) | naming extension integration test |
| **H6** | Transaction and security context propagation (provided APIs; Mansart/Kerckhoffs adapters as engine adapters) | propagation tests on the assembled runtime |
| **H7** | Official TCK run, `TCK.md`; candidate to move to `vidocq-preview/` when usable | the TCK itself |

## 8. Decisions and open questions

| # | Question | State |
|---|---|---|
| D1 | The brick is named **huygens** (RFC tree, `MONOREPO.md` §11; Christiaan Huygens, pendulum clock) | decided by the maintainer, 2026-12-25 |
| D2 | Target: full Concurrency 3.1 as required by Web Profile 11, in incubator first | **decided by the maintainer, 2026-12-25** |
| D3 | Q1: context propagation through the **spec's own SPI** (`jakarta.enterprise.concurrent.spi`) + a `ThreadContextProvider` adapter in `huygens-cdi-vauban` (option A) | **decided by the maintainer, 2026-12-25** (mechanism corrected the same day after reading the 3.1.1 API jar: the SPI is the spec's, not Vidocq's) |
| D4 | Q2: virtual threads as the default execution, `ManagedThreadFactory` threads implementing `ManageableThread` | **decided by the maintainer, 2026-12-25** (corrected: no `@MaxConcurrency` in 3.1); **revised by the maintainer, 2026-12-25**: the default `ManagedThreadFactory` creates **platform** threads (the spec default, `virtual()` defaults to `false`) — the Concurrency TCK probes `ManageableThread.isShutdown()` by running a returned thread's target directly, which an unstarted virtual thread never does (JDK 25 no-op `run()`); the executors' own pools stay on virtual threads |
| D5 | Q3: JNDI binding deferred to the runtime extension milestone | **decided by the maintainer, 2026-12-25** |
| D6 | Q4: build-time CDI wiring in `huygens-cdi-vauban` until the runtime extension exists | **decided by the maintainer, 2026-12-25** |
| D7 | API GAV `jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-api:3.1.1`, module `jakarta.concurrency`, packages `jakarta.enterprise.concurrent` + `…spi` | **verified 2026-12-25** against the jar in the local M2 |
| D8 | JNDI default names, Web Profile mandate scope, TCK distribution shape, `ThreadContextProvider` discovery mechanism, exact CDI injection rules | **(to verify)** against the spec document and the EE4J sources |
| D9 | Point 2 (JNDI follow-on): definition `context` refs resolved at build against the deployment's `@ContextServiceDefinition`s; every definition `name` bound through the runtime extension (`DefinitionNames`, Noether pattern; JNDI-only definitions get a bean with the internal `@HuygensBinding(name)` qualifier — proven to survive the freeze); `@Asynchronous.executor()` looked up through JNDI, the default reference served by the injected bean | **implemented 2026-12-25** (commits `edc2e1de56`..`e891d9b39a`) |
| D10 | H6 scope: transaction provider APIs-only in `huygens-transactions` (TM as a CDI bean; propagated implemented with the two-threads-one-transaction constraint documented — the spec leaves propagation optional); security via a new public `kerckhoffs-api` module (`CallerContext` SPI: overlay + web-layer fallback), decided by the maintainer 2026-12-25 | **decided by the maintainer, 2026-12-25** |
| D11 | Provider assembly wiring (which runtime extension puts `huygens-transactions` / `huygens-security` on the application path — the concurrency extension with the spec APIs, or the mansart/kerckhoffs extensions when those contexts are present) | **open** — follow-up, with the maturity move |

## 9. Bootstrap checklist (state at scaffold H0, 2026-12-25)

- [x] Worktree `vidocq/feat/huygens-concurrency/` (branch `feat/huygens-concurrency`, base `origin/main`)
- [x] Workspace analysis: tracking (vidocq#72, WEB-PROFILE.md, ROADMAP 1.1.0), incubator model (tassis), naming trace (MONOREPO.md §11)
- [x] This PLAN.md, corrected the same day against the 3.1.1 API jar (no `@MaxConcurrency`; the context SPI is the spec's own `jakarta.enterprise.concurrent.spi`)
- [x] Maintainer sign-off on D2–D6 (2026-12-25)
- [x] H0 scaffold: brick folder, POMs, `module-info.java`, grouping POM module, `components.json` entry `[HUYGENS]`, `AGENTS.md`/`README.md`/`BUG.md`/`BENCH.md` skeletons — build verified from the worktree root (`-pl …/huygens/huygens-core -am verify` green; full reactor `validate` green, 424 projects)
- [x] Commit and push `feat/huygens-concurrency` (no pull request yet: the maintainer wants a stable status with TCK first)
- [x] H1: `ManagedExecutorService` on virtual threads — TDD red→green→refactor, 16 tests green (`HuygensManagedExecutorServiceTest`); the spec API module graph (jakarta.cdi, jakarta.interceptor, jakarta.inject, jakarta.annotation, jakarta.cdi.lang.model) declared `provided` in `huygens-core` so the module path resolves at test runtime; `getContextService()` is an explicit `UnsupportedOperationException` placeholder until H2
- [x] H2 done on this branch (maintainer instruction 2026-12-25: the Vauban-side change lives here, merge gated on everything working incl. CDI TCK):
  - **Vauban-side API** (commit `feat(context)`): `RequestContext.captureRequest()` / `bindRequest(captured)` (opaque `CapturedRequest`, imperative per-thread binding, previous binding returned for restore) + `WebContexts.currentSession()`; own tests in vauban (`RequestContextPropagationTest` 4 tests, `SessionContextTest` +1); vauban-core 1966 tests + webcontexts 35 tests, 0 failure.
  - **huygens-cdi-vauban** (6 tests green, incl. end-to-end executor+provider+Vauban): `VaubanThreadContextProvider` (type `"CDI"`) propagates the request context (shared instances) and the session; `clearedContext` runs the task with none; discovered via module-info `provides` + `META-INF/services`; surefire `useModulePath=false` (vauban-webcontexts precedent). `ContextCapture.of(...)` and the `HuygensManagedExecutorService(ContextCapture)` constructor are public for explicit provider wiring.
- [x] H2 remaining — `createContextualProxy` (direction decided by the maintainer 2026-12-25: code generation first, `java.lang.reflect.Proxy` **only as a documented fallback** for portability across stacks): `ContextualProxyFactory` + `ClassFileProxyGenerator` (Class-File API, JEP 484 — direct bytecode dispatch, catch-all finally handler, `GENERATE_STACK_MAPS`, cache per interface set, `addReads` + export checks, refusal of sealed/non-public-outside-our-package interfaces) + `ContextualInvocationHandler` (JDK proxy fallback, same semantics) + `ContextualProxy` marker for `getExecutionProperties`; `ContextCapture.capture(props)` passes execution properties to the providers; `ContextCapture.Restorer` now implements the SPI's `ThreadContextRestorer`. 13 proxy tests green (11 factory + 2 service), huygens-core 48 tests, full reactor verify green. APT is not applicable here (the interfaces are arbitrary runtime types) — recorded.
- [x] H3: scheduling — `HuygensManagedScheduledExecutorService` (one-shot delays, fixed rate/delay, `Trigger` repetition with `LastExecution`/`skipRun`, API `CronTrigger` unmodified), `HuygensScheduledFuture` (future + runnable + contextual marker), `HuygensLastExecution`; context captured at schedule() time; `ManagedTask` properties/listener wired; JDK-default shutdown policy. 14 tests green, commit `b54298d8ff`.
- [~] H4 in progress: CDI integration — `HuygensAsynchronousInterceptor` done (moved to `io.vidocq.huygens.cdi.vauban` per the module table; 4 unit tests + 3 end-to-end tests green on a real Vauban container: submits `proceed()` to the injected executor, the body completes the container future via `Asynchronous.Result.complete`, spec return-type check, exception propagation); default injectable beans + Build Compatible Extension done (`HuygensCdiExtension`: 3 synthetic `@ApplicationScoped` beans — `ManagedExecutorService`, `ManagedScheduledExecutorService`, `ContextService` — with creators/disposers, `@ClientProxies` build-time client proxies via `vauban-processor`, interceptor registered through `ScannedClasses.add`; 5 tests green; the engine's assembly facade `io.vidocq.huygens.core.Huygens` exported from `huygens-core`); frozen-extension test done (3 tests: run-at-start control, frozen start behaves the same, a definition with qualifiers survives the freeze); definition annotations done (@ManagedExecutorDefinition/@ManagedScheduledExecutorDefinition/@ContextServiceDefinition read at build — qualifiers produce injectable beans, repeatable containers honored, propagated/cleared/unchanged honored via the engine's context treatments, overlap and unsupported tuning (maxAsync, hungTaskThreshold, named context) refused with a DeploymentException; a definition without qualifiers is JNDI-only and produces no bean yet); @Schedule/runAt done (ScheduleTriggers maps fluent fields/cron to the spec CronTrigger, skipIfLateBy wrapper, composite schedules; the interceptor runs the method at the scheduled times until the future completes, a non-null return or an exception — 5 unit tests + 1 temporal end-to-end test); H5 ManagedThreadFactory done (`HuygensManagedThreadFactory`: virtual threads by default per D4 — virtual threads do not implement `ManageableThread` per the spec javadoc; platform threads implement it when `virtual = false`, with the definition's `priority` honored and the factory's shutdown mark readable through `isShutdown()`; the context is captured once on the factory's creating thread per the spec javadoc and applied around every task, `newThread(ForkJoinPool)` establishes it once per worker in `onStart`/`onTermination`; 5 core tests green; facade `Huygens.defaultManagedThreadFactory()`/`managedThreadFactory(...)`/`shutdownManagedThreadFactory(...)`; CDI: default injectable bean + `@ManagedThreadFactoryDefinition` read at build — qualifiers produce injectable beans, `virtual`/`priority` honored through build parameters, named `context` references and out-of-range priorities refused with a DeploymentException, a definition without qualifiers is JNDI-only; `@ClientProxies` now lists four interfaces; 6 adapter tests green including the default bean); module-path proof vehicle done (`huygens-cdi-vauban-module-it`, pattern tassis-cdi-vauban-module-it: an application module whose APT-wired bean injects the four default resources on the module path, nothing opened to the container; never published, sonar.skip); JNDI default names done in staging (`vidocq-runtime-huygens-concurrency-extension`, [RUNTIME] component: assembles huygens-core + huygens-cdi-vauban onto the application path — the adapter BCE is picked up by ServiceLoader, the Mansart pattern — and binds java:comp/DefaultManagedExecutorService, DefaultManagedScheduledExecutorService, DefaultManagedThreadFactory, DefaultContextService through a ConcurrencyNames JndiBindings bean, resolvable-only; live lookup proven in ConcurrencyNamesLookupTest; the extension catalog, BeanApi.GIVEN_BY and the tooling id table updated; STAGING: deploy.skip, not in the BOM, until Huygens moves to vidocq-preview — the maturity move is the maintainer's call); follow-on: resolve definition name/context references against these names (unblocks the refused context refs and @Asynchronous.executor()), then H6
- [x] Point 2 (JNDI follow-on, decided scope 2026-12-25): (a) core — executors, scheduled executor and thread factory take a per-type treatments map, facade `managedExecutorService`/`managedScheduledExecutorService`/`managedThreadFactory` over propagated/cleared/unchanged lists, the default reference keeping the all-propagated capture (8 new core tests, 110 green); (b) adapter — a definition's `context` attribute naming another `@ContextServiceDefinition` of the deployment is resolved at build, the resource captures with that definition's lists, an unknown name stops the deployment (5 new tests incl. a discovered test provider); (c) every definition `name` bound through the runtime extension — `HuygensDefinitions` listing bean (strings only, freeze-safe), JNDI-only definitions get a bean with the internal `@HuygensBinding(name)` qualifier (no injection point can match it; qualifier instance and member value proven to survive the freeze), `DefinitionNames` JndiBindings binds each name to `JndiTarget.Bean(type, qualifiers)` — the definition's own qualifiers instantiated through the container's `AnnotationInstanceFactory`, or the internal binding literal — only when the target resolves; live lookup of a qualified and of a JNDI-only definition proven; (d) `@Asynchronous.executor()` resolved through JNDI (default reference served by the injected bean), proven end to end by a method whose named executor clears the CDI context while the default propagates it. Sonar gate green (88.4 % new coverage, 0 new issues).
- [x] H6: transaction and security context propagation. **Transaction** — new module `huygens-transactions`, APIs only: a `ThreadContextProvider` of type `Transaction` over the standard `jakarta.transaction` API, the `TransactionManager` looked up as a CDI bean (`CDI.current()`), the way the assembled runtime exposes it; cleared suspends the execution thread's transaction for the task and resumes it after (the spec javadoc semantic, equivalent to `ManagedTask.TRANSACTION=SUSPEND`); propagated resumes the submitter's transaction on the execution thread — the spec leaves this optional, implemented with the two-threads-one-transaction constraint documented in the javadoc; a deployment without a `TransactionManager` bean gets no-op snapshots and still runs; `requires jakarta.transaction` deliberately non-static so the provider never enters a ServiceLoader scan without the API. Proven end to end on a real Vauban container (7 tests). **Security** — Kerckhoffs derived the caller only from the request being served; new module `kerckhoffs-api` (no dependency but java.base) with the public `io.vidocq.kerckhoffs.api.CallerContext` SPI (decision D10): `currentCaller()` reads the overlay bound on the thread, else the fallback the web layer registers at deployment start; `bind(Optional)` binds a caller — empty is the cleared, unauthenticated context — and returns the restorer; `DefaultSecurityContext` and the injected `Principal` consult the overlay first, role checks fail closed under an overlay (no roles in the capture, authorization is K3); kerckhoffs-foy registers the request-derived fallback with a Startup observer. New module `huygens-security`: the `Security` provider over that SPI (engine-adapter exception, provided), cleared binds no caller. Proven end to end through ServiceLoader discovery (4 tests). Full kerckhoffs reactor green after the SPI extraction. **Follow-up (D11)**: which runtime extension puts the two provider modules on the application path.
- [~] H7 in progress (2026-12-25): TCK runner on the assembled runtime (`vidocq-runtime-tck-huygens-concurrency`, behind `tck`, EJB vehicles excluded). Smoke `api.ManagedExecutors` + `api.ManagedTaskListener` + `api.ManagedTask`: **16/16 pass** (baseline 4 pass / 2 failures / 4 errors). Fixed on the way: (a) `<env-entry>` support end to end — foyer parses (`WebAppDescriptor.EnvEntryDef`), carries to the deployed context (`VidocqServletContext.envEntries()`), the foyer-servlet extension binds `java:comp/env` through an `EnvEntriesProvider` naming bean + a `ServletDeploymentListener` (commits `dc17792a47`..`b8060cf45d`); (b) D4 revised by the maintainer — the default `ManagedThreadFactory` creates platform threads (the TCK probe submits the returned thread as a `Runnable`, a no-op on an unstarted virtual thread under JDK 25; spec default `virtual=false`); (c) `ManagedTaskListener` wiring on `submit` — new `ManagedFutureTask` (submitted/starting/done, done carries the failure, aborted then done on cancel, rejected still gets done), execution properties reach the capture; the scheduled executor's failure path aligned on the spec javadoc (taskDone carries the failure, taskAborted is cancellation-only, cancel ends with taskDone). huygens-core 117 tests, huygens-cdi-vauban 48 tests green. Follow-ups: full TCK run, `invokeAll`/`invokeAny` listener notification, EJB-flavored method excludes, signature tests, `run-official-tck-concurrency-3.1.sh`.
