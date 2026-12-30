# Jakarta EE Web Profile 11 — planning

This document tracks the planning work for going beyond **Jakarta EE Core Profile 11**
(see `CERTIFICATION.md`) towards **Jakarta EE Web Profile 11** certification. It is a
gap analysis and a pointer to the per-gap tracking issues and design docs — not yet a
certification process document (that will follow the same shape as `CERTIFICATION.md`
once the gaps below are closed).

> Status: **in progress** — Servlet, Server Pages, Expression Language, Data and WebSocket delivered;
> Persistence (Noether) and Security (Kerckhoffs) released as previews in 0.4.0 (2026-11-24);
> Concurrency in progress.
> Umbrella tracking issue:
> [vidocq#67](https://codefloe.com/Vidocq/vidocq/issues/67).

## 1. What Web Profile 11 requires beyond Core Profile 11

Web Profile 11 is a superset of Core Profile 11 (all seven Core Profile specs,
already tracked in `CERTIFICATION.md`) plus:

| Specification | Version | Vidocq brick | Status (2026-11-14, or the date given) | Target |
|---|---|---|---|---|
| Jakarta Servlet | 6.1 | `foy` | ✅ official TCK 1707/1714, 7 skipped (HTTP/2 push), 0 errors (`foy/TCK.md`); 1704/1714 on the assembled runtime (`vidocq-runtime-integration-tests/TCK.md`); extension `vidocq-runtime-foy-servlet-extension` | done |
| Jakarta Server Pages | 4.0 | `ibarra` | ✅ official TCK 682/682, pages precompiled at build time; extension `vidocq-runtime-ibarra-pages-extension` | done |
| Jakarta Expression Language | 6.0 | `peano` | ✅ official TCK 361/361 and signatures; extension `vidocq-runtime-peano-el-extension` | done |
| Jakarta Data | 1.0 | `mansart-jakarta-data` | ✅ official TCK 73/73 + signature (SQL; NoSQL out of scope) | done |
| Jakarta Transactions (JTA) | 2.0 | `mansart-transactions` | 🟡 (2026-12-27) two-phase commit across XA resources, with a single-phase resource committed last, a recovery journal (in memory by default, on disk when `vidocq.tx.recovery.log` names a file) and, with that file, a recovery of the XA pools at start; CDI transactional observers; TCK smoke 5/5. To come: the full suite (its leaf runs and its signature test, step M6c of `mansart-transactions/TCK.md`), an end-to-end crash test — [#282](https://codefloe.com/Vidocq/vidocq/issues/282) | 1.1.0 |
| Jakarta Persistence (JPA) | 3.2 | [`noether`](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-preview/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/noether) (Antoine's project, split out of Mansart) | 🟡 (2026-11-16) extension `vidocq-runtime-noether-persistence-extension` on `main` ([#541](https://codefloe.com/Vidocq/vidocq/pulls/541)): the persistence units an application injects, declared in a `persistence.xml` or by `vidocq.persistence.*` keys, are created at start, so a unit that cannot be created fails the start; three integration test modules, and the Persistence panel of the dev console. TCK 2131/2135 (0 failures, 4 skips of the TCK itself) on the full 3.2.1 suite with one fixture backported from upstream, PostgreSQL 17, measured on 2026-10-22 on the brick alone and not rerun since: a local run, not an official result. Released as a preview in 0.4.0 (2026-11-24), no certification claim; it stays a preview in 1.0.0 (decided on 2026-12-23), and the official unpatched TCK run and the move out of `vidocq-preview/` are the work of 1.1.0 — [#283](https://codefloe.com/Vidocq/vidocq/issues/283) | 1.1.0 (official TCK run, out of preview) |
| Jakarta Validation (Bean Validation) | 3.1 | `erasmus` | 🟡 21/22 built-in constraints; cascading, groups, executable validation, TCK and runtime extension to do — [#64](https://codefloe.com/Vidocq/vidocq/issues/64) | 1.1.0 |
| Jakarta Concurrency | 3.1 | `huygens` | 🚧 (2026-12-28) in progress on the branch `feat/huygens-concurrency`, not on `main` yet; official TCK on the assembled runtime, EJB vehicles excluded: 145 of 169 tests pass, 10 failures, 14 skipped (local run of 2026-12-27) — [#72](https://codefloe.com/Vidocq/vidocq/issues/72) | 1.1.0 |
| Jakarta WebSocket | 2.2 | `foy` (`foy-websocket`) on Chappe | ✅ (2026-12-30) server and client APIs: programmatic, `@ServerEndpoint` and `@ClientEndpoint` endpoints with CDI, encoders and decoders (`vidocq-runtime-foy-websocket-extension`, on Foy); official TCK 737/737 against `foy-websocket`, signature test included, in the nightly TCK build (`foy/TCK.md`); `permessage-deflate` not negotiated — [#65](https://codefloe.com/Vidocq/vidocq/issues/65) | done |
| Jakarta Security | 4.0 | [`kerckhoffs`](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-preview/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/kerckhoffs) (`kerckhoffs-core`, `kerckhoffs-cdi`, `kerckhoffs-foy`) | 🚧 (2026-11-16) extension `vidocq-runtime-kerckhoffs-security-extension` on `main` ([#603](https://codefloe.com/Vidocq/vidocq/pulls/603)): the in-memory identity store and an application's own stores behind the `IdentityStoreHandler`, the built-in BASIC and FORM mechanisms, an application's own mechanism or mechanism handler, `@AutoApplySession`, `@RememberMe` (its expression attributes through Peano), the `SecurityContext` and `Principal` beans with the programmatic `authenticate(...)`, served on Foy's authentication hook. Partial local run of the official TCK on the assembled runtime, not a certification: 13 applications green, 81 tests (`vidocq-runtime-integration-tests/TCK.md`); red: `app-mem-basic-decorate` (1/2: Vauban applies no `@Decorator`, CDI Full). To come: the custom FORM mechanism (its TCK application needs Faces), `@LoginToContinue` with expression attributes, `SecurityContext.hasAccessToWebResource` and `getAllDeclaredCallerRoles`, the database and LDAP identity stores, OpenID Connect, the TCK applications that need an EJB; milestones in the brick's `PLAN.md` — [#63](https://codefloe.com/Vidocq/vidocq/issues/63) | 1.1.0 |
| Jakarta Authentication | 3.1 | `kerckhoffs` (`kerckhoffs-authentication`) | 🚧 (2026-11-16) the slice of the Servlet Container Profile that Security stands on: each request goes through one server authentication module, the one that puts the `HttpAuthenticationMechanism` in service; `AuthConfigFactory`, the registration of other modules and the rest of the specification to come; its official TCK is not run yet — [#63](https://codefloe.com/Vidocq/vidocq/issues/63) | 1.1.0 |
| Jakarta Authorization (not a required component of Web Profile 11: Kerckhoffs brings it as the base its access decisions stand on) | 3.0 | `kerckhoffs` (`kerckhoffs-authorization`) | 🚧 (2026-11-16) on Foy's access hook, the `Policy` of the `PolicyFactory` decides each request as a `WebResourcePermission`, with the `PrincipalMapper` of the policy context; an application may register its own policy; assembled by the runtime extension ([#623](https://codefloe.com/Vidocq/vidocq/pulls/623)); `PolicyConfiguration`, the other web permissions (`WebUserDataPermission`, `WebRoleRefPermission`) and the rest of the specification to come; its official TCK is not run yet — [#63](https://codefloe.com/Vidocq/vidocq/issues/63) | 1.1.0 |
| Jakarta Standard Tag Library | 3.0 | [`bodoni`](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/bodoni) | 🟡 official Tags TCK 541/541 on Ibarra + Foy + Peano (not a certification), runtime extension `vidocq-runtime-bodoni-jstl-extension`; portable handlers on the JSTL API, optionally inlined by Ibarra at build time; `sql:` JNDI names resolve through the runtime naming extension ([#297](https://codefloe.com/Vidocq/vidocq/issues/297)) — [#266](https://codefloe.com/Vidocq/vidocq/issues/266) | 0.4.0-RC1 |
| Jakarta Debugging Support for Other Languages | 2.0 | `ibarra` | ❌ SMAP not checked yet — [#73](https://codefloe.com/Vidocq/vidocq/issues/73) | 1.1.0 |
| Jakarta Contexts and Dependency Injection | 4.1 **Full** | Vauban | ❌ Vauban implements CDI **Lite** (TCK 774/774); Full 4.1 planned, groundwork in 1.1.0, Full in 1.2.0, following the [CDI 4.1 Full study](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban/docs/superpowers/plans/2026-10-19-cdi-4.1-full-study.md); no CDI 5 for now — [#691](https://codefloe.com/Vidocq/vidocq/issues/691) | 1.2.0 |
| — Portable Extensions (part of CDI Full) | — | Vauban | ❌ isolated module, architecture decided — [#692](https://codefloe.com/Vidocq/vidocq/issues/692) | 1.2.0 |
| Jakarta Enterprise Beans Lite | 4.0 | — | ❌ no implementation; needs CDI Full and Transactions — [#71](https://codefloe.com/Vidocq/vidocq/issues/71) | 1.2.0 |
| Jakarta Faces | 4.1 | — | ❌ no implementation; **written from scratch** (decision of 2026-10-19), needs CDI Full and EL — [#66](https://codefloe.com/Vidocq/vidocq/issues/66) | 1.3.0 |

Certification against Web Profile 11 is planned for **1.4.0**. Versions and dates:
[`ROADMAP.md`](ROADMAP.md#release-plan).

(Jakarta Annotations, DI, Interceptors, JSON-P, JSON-B, REST are already covered by
the Core Profile 11 baseline, cf. `CERTIFICATION.md` §1.)

> Revision note (2026-09-06): the first version of this table omitted Enterprise
> Beans Lite 4.0, Concurrency 3.1, Server Pages 4.0 and Debugging Support 2.0. They
> are all required by Web Profile 11 and are now tracked (#71, #72, #73).

## 2. Why CDI Full is the pivotal gap

Almost every other gap above eventually needs CDI beans for injection (Security's
`HttpAuthenticationMechanism`, Validation's method-validation interceptor, WebSocket's
`@ServerEndpoint`, Faces' managed beans). Sequencing therefore matters: CDI Full is
tracked first, and specifically its **Portable Extensions** sub-problem, because it is
the one piece of CDI Full that does not fit the existing static-codegen pipeline (APT +
Class-File API) used everywhere else in the ecosystem. Full analysis, including the
architecture decision (an isolated, opt-in runtime-codegen module using the Class-File
API at runtime instead of a third-party bytecode library), lives in
[`vauban/CDI-FULL.md`](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban/CDI-FULL.md).

## 3. Tracking issues

| Gap | Issue |
|---|---|
| CDI 4.1 Full (decorators, conversation scope, EL, `BeanManager`) | [vidocq#691](https://codefloe.com/Vidocq/vidocq/issues/691) |
| Portable Extensions — isolated legacy runtime-codegen module | [vidocq#692](https://codefloe.com/Vidocq/vidocq/issues/692) |
| Jakarta Security 4.0 / Authentication 3.1 / Authorization 3.0 (Kerckhoffs) | [vidocq#63](https://codefloe.com/Vidocq/vidocq/issues/63) |
| Jakarta Validation 3.1 (Bean Validation) | [vidocq#64](https://codefloe.com/Vidocq/vidocq/issues/64) |
| Jakarta WebSocket 2.2 (official TCK) | [vidocq#65](https://codefloe.com/Vidocq/vidocq/issues/65) |
| Faces 4.1 (from scratch) | [vidocq#66](https://codefloe.com/Vidocq/vidocq/issues/66) |
| Standard Tag Library 3.0 (Bodoni) | [vidocq#266](https://codefloe.com/Vidocq/vidocq/issues/266) |
| `java:` naming context backed by CDI (`vidocq-runtime-naming-extension`): names declared in `vidocq.properties` (`vidocq.naming.*`: beans and links, four distinct namespaces) delivered; `@Resource` on the fields, the setters and the class of a bean delivered (`vauban-resources`, which the naming extension brings); `env-entry` and the references of `web.xml` with a `lookup-name` delivered; `@DataSourceDefinition` delivered (the Mansart pool extension creates the pool); `<data-source>` delivered (`vidocq-runtime-mansart-pool-webxml-extension`) | [vidocq#297](https://codefloe.com/Vidocq/vidocq/issues/297) |
| Jakarta Enterprise Beans Lite 4.0 | [vidocq#71](https://codefloe.com/Vidocq/vidocq/issues/71) |
| Jakarta Concurrency 3.1 | [vidocq#72](https://codefloe.com/Vidocq/vidocq/issues/72) |
| Debugging Support 2.0 (SMAP for Server Pages) | [vidocq#73](https://codefloe.com/Vidocq/vidocq/issues/73) |
| Certification (1.4.0): deploy a standard `.war` file | [vidocq#1482](https://codefloe.com/Vidocq/vidocq/issues/1482) |
| Certification (1.4.0): two WARs behind one listener, for the Servlet TCK | [vidocq#874](https://codefloe.com/Vidocq/vidocq/issues/874) |
| Certification (1.4.0): the Jakarta EE 11 Platform TCK, Web Profile part, on the assembled runtime | [vidocq#1483](https://codefloe.com/Vidocq/vidocq/issues/1483) |
| Certification (1.4.0): the TCK tests left out for want of Enterprise Beans, Faces or CDI Full | [vidocq#1484](https://codefloe.com/Vidocq/vidocq/issues/1484) |
| Certification (1.4.0): evidence and filing | [vidocq#1485](https://codefloe.com/Vidocq/vidocq/issues/1485) |
| Certification (1.4.0): security audit of the web tier | [vidocq#1486](https://codefloe.com/Vidocq/vidocq/issues/1486) |
| Certification (1.4.0): comparative benchmarks of the web tier | [vidocq#1487](https://codefloe.com/Vidocq/vidocq/issues/1487) |
| **Umbrella** | [vidocq#67](https://codefloe.com/Vidocq/vidocq/issues/67) |

## 4. Decided: the target is Web Profile 11 certification

Decided on 2026-11-09: Vidocq aims at **Jakarta EE Web Profile 11 certification**, and therefore at the
certification of each of its constituent specifications, Persistence 3.2 included. This closes the question this
section used to leave open (is a partial Web Profile certifiable, or are all constituent specifications mandatory?):
as for Core Profile 11 (`CERTIFICATION.md` §1, two-tier profile/constituent model), every constituent specification
is required, so the view layer (Server Pages, Expression Language, Standard Tag Library, Faces) and Enterprise
Beans Lite are in scope. The view layer keeps the ecosystem's rules: pages compiled at build time (Ibarra), Faces
written from scratch. The sequencing and the dates of the release plan are unchanged: certification in 1.4.0
([`ROADMAP.md`](ROADMAP.md#release-plan)). Tracked in [#66](https://codefloe.com/Vidocq/vidocq/issues/66) and the
umbrella [#67](https://codefloe.com/Vidocq/vidocq/issues/67).

The context below is kept as the record of the alternative that was set aside.

Context for that decision: Quarkus and Helidon deliberately target Core Profile +
MicroProfile and *not* Web Profile. Faces, Server Pages and Enterprise Beans are the
parts of Jakarta EE that cloud-native deployments have largely moved away from. A
"Web Profile minus the view layer" (Core Profile + Servlet + Data + Persistence +
Security + Validation + WebSocket + Concurrency) is not certifiable as such, but is
what is actually deployed on Kubernetes today. Both targets were legitimate; the full Web Profile was chosen.

## 5. Kubernetes as the deployment platform — what it does and does not replace

Vidocq already follows the "one application = one process = one OCI image" model
(Java SE runtime, fat jar / jlink via `vidocq-runtime-maven-plugin`, extensions
discovered by `ServiceLoader`) rather than the legacy "application server hosting N
archives" model. Targeting Kubernetes as the deployment platform for a Web Profile
runtime is therefore not a new architecture — it is the mainstream one (Quarkus,
Helidon, Open Liberty, Payara Micro all do this). What matters is being precise about
**which application-server responsibilities Kubernetes actually takes over, and which
it does not**, because the temptation is to assume it solves more than it does.

### 5.1 Replaced by Kubernetes (and mostly already in place)

| Legacy application-server responsibility | Kubernetes equivalent | Vidocq status |
|---|---|---|
| Deployment, hot-deploy, multi-application hosting | `Deployment`, rolling updates, one image per app | ✅ existing model |
| Admin console / server configuration | `ConfigMap` / `Secret` → MicroProfile Config | ✅ `ravel` |
| Health checks / monitoring | readiness & liveness probes, OpenTelemetry | ✅ `knock`, `humboldt` |
| High availability / scaling | replicas, HPA | ✅ free |
| TLS termination, routing | Ingress / Gateway API | ✅ free |
| Cluster singletons, leader election (e.g. one active timer scheduler for Enterprise Beans `@Schedule`) | **Lease API** | ❌ to do — one of the few places where Kubernetes genuinely replaces app-server infrastructure ([#71](https://codefloe.com/Vidocq/vidocq/issues/71)) |

### 5.2 Not replaced by Kubernetes — still our problem

1. **Per-instance state.** `HttpSession`, `@SessionScoped`, `@ConversationScoped`
   (CDI Full), Faces view state, `@Stateful` session beans. Kubernetes replicates
   nothing. The only options are sticky sessions at the Ingress (fragile, lost on
   rescheduling), an external store (Valkey / Infinispan) behind the `SessionStore`
   SPI that `foy` already exposes, or a stateless-only discipline. This is directly
   tied to the CDI Full work: a conversation scope across replicas is state to be
   externalised, and Kubernetes does not change that.
2. **Transactions and XA recovery.** After a crash a transaction manager must replay
   its logs, which requires durable storage (`StatefulSet` + `PersistentVolumeClaim`,
   as Narayana does under Quarkus) or an architecture that avoids XA altogether (LRA,
   outbox). `mansart-transactions` does two-phase commit and keeps a recovery journal,
   in memory by default and on disk when `vidocq.tx.recovery.log` names a file: a pod
   that restarts must find that file again. Kubernetes does not help here.
3. **End-user identity.** Kubernetes manages *workload* identity (ServiceAccounts),
   not *user* identity. Jakarta Security's `IdentityStore` needs an external OIDC
   provider (Keycloak, Dex, …). A good fit for an OIDC-backed `IdentityStore`, but
   nothing Kubernetes-native ([#63](https://codefloe.com/Vidocq/vidocq/issues/63)).
4. **Runtime compilation.** Classic Server Pages engines run `javac` at request time;
   this conflicts with immutable images and with the static-generation philosophy.
   Build-time precompilation is the only sensible path
   ([#73](https://codefloe.com/Vidocq/vidocq/issues/73)).
5. **Persistence 3.2.** Now Noether, a repository of its own split out of `mansart`,
   with its runtime extension on `main` (§1); probably the largest single chunk of
   work after CDI Full, and entirely orthogonal to Kubernetes.

### 5.3 Plausible shape

- One application = one Java module + Vidocq extensions → minimal jlink image →
  distroless OCI image. This is the existing packaging path.
- An opt-in, zero-dependency **`vidocq-runtime-kubernetes-extension`** talking to the
  Kubernetes REST API through `java.net.http` (no fabric8 client): Lease-based leader
  election, downward API for pod identity, an external `SessionStore` implementation,
  PVC-backed transaction journal (`vidocq.tx.recovery.log`).
- **No operator / CRD.** Tempting, but scope creep: no value before there is a user
  base, and irrelevant to Web Profile conformance.

### 5.4 Honest assessment

Technical feasibility is not the risk — nothing above is exotic. The risk is
**volume**: roughly ten specifications to implement from scratch under the
zero-dependency rule, each with its own TCK (Faces, Persistence and Enterprise Beans
being notoriously heavy), plus the philosophical tension of making inherently stateful
specifications behave in a replicated, stateless-by-default environment. Kubernetes
solves the *operations* half of the "application server" problem; the *semantics* half
(state, transactions, identity) remains ours to implement.

## 6. Status

Updated on 2026-12-23 (Persistence stays a preview in 1.0.0, see the release plan; Persistence and Security were
released as previews in 0.4.0) on 2026-12-27 (naming and Transactions) and on 2026-12-28 (Concurrency, the tickets of 1.4.0) and on 2026-12-30 (WebSocket); the
other lines are those of 2026-11-14 and 2026-11-16.

- **Delivered:** Servlet 6.1 (Foy), Server Pages 4.0 (Ibarra, precompiled at build time),
  Expression Language 6.0 (Peano), Data 1.0 (Mansart), WebSocket 2.2 (Foy), each with its runtime extension and
  its official TCK passing; the `java:` naming context for data sources and transactions
  (`vidocq-runtime-naming-extension`, Vauban Naming), and `@Resource` injection into beans through it
  (`vauban-resources`).
- **In progress:** Persistence 3.2 (Noether, Antoine's project: released as a preview in 0.4.0, a preview in 1.0.0 too, official TCK run and move out of preview in 1.1.0), Validation 3.1 (Erasmus),
  Transactions 2.0 (two-phase commit and recovery delivered, full TCK to run),
  Concurrency 3.1 (Huygens, on a branch),
  Security 4.0 with Authentication 3.1 and Authorization 3.0 (Kerckhoffs: released as a preview in 0.4.0, default set of the official Security TCK green
  on the assembled runtime, 81 tests), Standard Tag Library 3.0 (Bodoni: runtime extension, official Tags TCK 541/541).
- **Not started:** Debugging Support (1.1.0); CDI Full and Enterprise Beans Lite
  (1.2.0); Faces, from scratch (1.3.0).
- Production readiness (1.0.0: fuzzing, soak and chaos tests, end-to-end benchmarks,
  security audit) comes before the Web Profile work; see `ROADMAP.md`.
- Kubernetes is the assumed deployment platform (§5); no Kubernetes-specific code exists yet.
- This document will grow a certification section (TCK binaries, filing process, results)
  in the same shape as `CERTIFICATION.md` for 1.4.0 ([#1485](https://codefloe.com/Vidocq/vidocq/issues/1485)).
