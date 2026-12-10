# Test Application Layer (PR 2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A small API in `vidocq-runtime-core` that builds the application's Vauban layer from the main and test
outputs as **one** module, gives the test libraries the reads and opens they need, and makes that layer the runtime's
installed layer for a boot, replacing the spike's reflection on `VidocqAppLayer.INSTALLED`.

**Architecture:** `TestLayerDirectory` merges the roots (test output first, as `--patch-module` orders them) into one
exploded directory, copied only when a root changed, through a sibling temporary directory and an atomic move.
`TestApplicationLayer` creates a Vauban layer over that directory with `VaubanLayerFactory.createAppLayer` (no Vauban
change), opens the module's packages to a given module, and activates/deactivates itself as `VidocqAppLayer`'s
installed layer and the thread context class loader. Several instances may exist at once (one per configuration,
spec §3); one is active at a time.

**Tech Stack:** Java 25, Java Modules (`ModuleLayer.Controller`), Vauban class loader, JUnit 6, Class-File API for
test fixtures.

**Spec:** `vidocq-runtime/docs/superpowers/specs/2026-12-10-in-process-vidocq-test-design.md` (§1, §5 item 2)

## Global Constraints

- Branch `feat/runtime-test-layer` from `origin/main`, worktree `vidocq/feat/runtime-test-layer` (mani, `BASE=origin/main`).
- PR title: `[RUNTIME] feat(core): the test application layer API (in-process @VidocqTest, step 2)`.
- No runtime reflection, no `java.lang.reflect.Proxy`, no new dependency; Java Modules only, Virtual Threads rule unaffected.
- Never install into `~/.m2`: build with `-Dmaven.repo.local=<scratch>/m2 -Dmaven.repo.local.tail=$HOME/.m2/repository`.
- Signed, signed-off commits with `Co-Authored-By:`; licence header copied byte for byte from a sibling file.
- SonarQube branch analysis before the first push; Error Prone runs only in CI: no concrete collection types in
  signatures (`NonApiType`), unread catch parameters are `_`.
- The API is internal: public only because `vidocq-runtime-junit` lives on the class path of an application's tests;
  its Javadoc says "Internal: for vidocq-runtime-junit; no compatibility promise".
- Copy, not a multi-root module (builder's call of spec §1, ruled here): `VaubanLayerFactory.createAppLayer` maps
  each module to one archive `Path` and `VaubanClassLoader` keeps one `ArchiveReader` per archive, so several roots
  per module would rewrite `vauban-classloader`.
- Package: `io.vidocq.runtime.core` (already exported without qualification), not a package of its own as spec §1
  says: the API needs `VidocqAppLayer`'s installed-layer state, which is package-private; a separate package would
  force public setters on `VidocqAppLayer`, a wider API than the one this plan adds. Ruling to report to the maintainer.

## Review Focus

1. Two Surefire forks of the same module merge into the same directory at the same time: each sees a whole
   directory, never a half-copied one (atomic move of a sibling temporary directory) — pinned in Task 1.
2. A class deleted from a root after an earlier run: the merged directory no longer has it (no stale class shadows the
   build) — pinned in Task 1.
3. A test-only package (present in test output only) is part of the module and is opened, not just the main ones —
   pinned in Task 2.
4. `activate()` while the runtime already has a non-test layer installed (a test that also calls `Vidocq.run()`):
   refused with a message, not silently replaced — pinned in Task 3.
5. `deactivate()` restores the context class loader that was active before `activate()`, even when called from the
   same thread after a failed boot — pinned in Task 3.

---

### Task 1: `TestLayerDirectory` — merge the roots into one exploded directory

**Files:**
- Create: `vidocq-runtime/vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/TestLayerDirectory.java`
- Test: `vidocq-runtime/vidocq-runtime-core/src/test/java/io/vidocq/runtime/core/TestLayerDirectoryTest.java`

**Interfaces:**
- Produces: `static Path TestLayerDirectory.merge(List<Path> roots, Path target) throws IOException` (package-private
  class, package-private method). Earlier roots win on the same relative path. A root that does not exist is skipped
  (no test output yet). Returns `target`. Writes `target/.vidocq-test-layer.stamp`: one line per file of every root,
  `<root index>\t<relative path>\t<size>\t<last modified millis>`, sorted; when the stamp computed from the roots equals
  the one in `target`, nothing is copied. Otherwise the merge is written to a sibling `target.getFileName() + ".tmp-" +
  ProcessHandle.current().pid() + "-" + System.nanoTime()`, then moved onto `target` with `ATOMIC_MOVE` after deleting
  the old `target` (on `AccessDeniedException`/`DirectoryNotEmptyException` from a concurrent writer: delete the temp
  directory and keep the other writer's result if its stamp matches).

- [ ] **Step 1: Write the failing tests** (`@TempDir`, files written with `Files.writeString`)

```java
@Test void theFirstRootWinsOnTheSamePath()        // main/META-INF/vauban-beans.list="main", test/...="test+main" → "test+main"
@Test void theFilesOfBothRootsAreThere()          // main/a/A.class + test/b/BTest.class → both under target
@Test void aMissingRootIsSkipped()                // roots [absent test dir, main] → main's files only, no exception
@Test void unchangedRootsAreNotCopiedAgain()       // merge twice; target/a/A.class lastModified unchanged after the 2nd
@Test void aFileRemovedFromARootDisappears()       // merge, delete main/a/Old.class, merge → target/a/Old.class absent
@Test void concurrentMergesLeaveAWholeDirectory()  // 4 virtual threads merge 200 files into the same target at once;
                                                  // after join: 200 files, each content equal to its source
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./mvnw -ntp -o -pl vidocq-runtime/vidocq-runtime-core verify -Dtest=TestLayerDirectoryTest -Dsurefire.failIfNoSpecifiedTests=false` (+ scratch repo flags)
Expected: compilation failure, `cannot find symbol: class TestLayerDirectory`.

- [ ] **Step 3: Implement `TestLayerDirectory.merge`** as specified in Interfaces.

- [ ] **Step 4: Run them to verify they pass** — same command. Expected: `Tests run: 6, Failures: 0, Errors: 0`.

- [ ] **Step 5: Commit** — `feat(core): merge the main and test outputs into one test layer directory`

---

### Task 2: `TestApplicationLayer.create` and `openTo`

**Files:**
- Create: `vidocq-runtime/vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/TestApplicationLayer.java`
- Test: `vidocq-runtime/vidocq-runtime-core/src/test/java/io/vidocq/runtime/core/TestApplicationLayerTest.java`

**Interfaces:**
- Consumes: `TestLayerDirectory.merge(List<Path>, Path)`.
- Produces (public, Javadoc "Internal: for vidocq-runtime-junit"):
  - `public static TestApplicationLayer create(List<Path> roots, Path mergedDirectory, List<Path> libraries) throws IOException`
    — merges `roots`, then `VaubanLayerFactory.createAppLayer([mergedDirectory] + libraries, parentLayer,
    Thread.currentThread().getContextClassLoader(), <the sjar-or-empty PluginContext VidocqAppLayer uses>)`; parent
    layer as in `installIfConfigured()` (the runtime module's layer, or the boot layer on the class path). Does not
    install anything. `IOException` "No Java module found on the application path ..." from Vauban surfaces unchanged.
  - `public ClassLoader loader()`, `public ModuleLayer layer()`
  - `public Module module()` — the module whose archive is `mergedDirectory`.
  - `public void openTo(Module other)` — `controller.addReads(module(), other)` and, for every package of `module()`,
    `controller.addOpens(module(), pkg, other)`. `other` may be an unnamed module.
  - `public void close() throws IOException` — closes the loader; the instance is unusable afterwards
    (`IllegalStateException` from `activate`).
  - `pluginContext()` of `VidocqAppLayer` becomes package-private `static` so both share it (no copy).

Fixtures: the module and classes are written with the Class-File API, as `VidocqAppLayerModuleTest` does
(`ClassFile.of().buildModule(ModuleAttribute...)` for `module-info.class`, one empty public class per package):
main root = `module acme.app` + `acme/app/Main.class`; test root = `acme/app/test/MainTest.class` (no
`module-info.class`).

- [ ] **Step 1: Write the failing tests**

```java
@Test void theModuleHoldsTheMainAndTheTestPackages()
    // layer.module().getName()=="acme.app"; getPackages() == {"acme.app", "acme.app.test"}
@Test void theTestClassLoadsFromTheLayer()
    // Class.forName("acme.app.test.MainTest", false, layer.loader()).getModule() == layer.module();
    // layer.loader() instanceof io.vidocq.vauban.classloader.VaubanClassLoader
@Test void everyPackageIsOpenedToTheGivenModule()
    // var junit = getClass().getClassLoader().getUnnamedModule(); layer.openTo(junit);
    // layer.module().canRead(junit) && isOpen("acme.app", junit) && isOpen("acme.app.test", junit)
@Test void twoLayersOverTheSameRootsAreDistinct()
    // two create() calls with the same roots and mergedDirectory: different loaders, both load acme.app.Main
@Test void aDirectoryWithoutAModuleFailsWithVaubansMessage()
    // roots without module-info.class → IOException whose message starts with "No Java module found on the application path"
```

- [ ] **Step 2: Run them to verify they fail** — `-Dtest=TestApplicationLayerTest`. Expected: `cannot find symbol: class TestApplicationLayer`.

- [ ] **Step 3: Implement `create`, the accessors, `openTo`, `close`** per Interfaces.

- [ ] **Step 4: Run them to verify they pass** — Expected: `Tests run: 5, Failures: 0, Errors: 0`.

- [ ] **Step 5: Commit** — `feat(core): build the test application layer over the merged outputs`

---

### Task 3: `activate` / `deactivate` — the installed layer for a boot

**Files:**
- Modify: `vidocq-runtime/vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/VidocqAppLayer.java`
- Modify: `.../TestApplicationLayer.java`
- Test: `.../TestApplicationLayerTest.java`

**Interfaces:**
- Produces in `VidocqAppLayer` (package-private):
  - `static void installTest(VaubanLayerFactory.AppLayer layer, List<Path> roots)` — refuses with
    `IllegalStateException("An application layer is already installed (<origin>): a @VidocqTest cannot boot over it")`
    when `INSTALLED` holds a layer that is not a test layer; otherwise sets `PARENT_LOADER_BEFORE_INSTALL` (current
    TCCL, only when no test layer is installed yet), `INSTALLED`, `INSTALLATION = new Installation("test layer",
    roots as strings, false, Map.of())`, the TCCL and `CommonPoolThreadFactory.useLoader(layer.loader())`. Does not
    close a previously active test layer.
  - `static void uninstallTest(VaubanLayerFactory.AppLayer layer)` — when `INSTALLED` is `layer`: clears `INSTALLED`
    and `INSTALLATION`, restores the TCCL and the common pool loader to `PARENT_LOADER_BEFORE_INSTALL`; otherwise does
    nothing. Does not close the loader (the owner closes it).
- Produces in `TestApplicationLayer`: `public void activate()`, `public void deactivate()`, both delegating to the
  above.

- [ ] **Step 1: Write the failing tests** (each restores the TCCL in `finally`)

```java
@Test void activateMakesItTheInstalledLayer()
    // after activate: TCCL == layer.loader(); VidocqAppLayer.installedLayer() == layer.layer();
    // VidocqAppLayer.alreadyInLayer(); VidocqAppLayer.installation().origin() == "test layer"
@Test void deactivateRestoresTheLoaderOfBeforeActivate()
    // TCCL before == X; activate; deactivate → TCCL == X, installedLayer() == null
@Test void activatingASecondLayerReplacesTheFirst()
    // a.activate(); b.activate(); installedLayer()==b.layer(); b.deactivate() → TCCL == the loader of before a
@Test void activateOverANonTestLayerIsRefused()
    // -Dvidocq.app.path=<a module dir>; VidocqAppLayer.installIfConfigured(); then test.activate() →
    // IllegalStateException message contains "already installed" and "@VidocqTest"; cleanup with resetForReload()
@Test void aClosedLayerCannotBeActivated()          // close(); activate() → IllegalStateException
```

- [ ] **Step 2: Run them to verify they fail** — `-Dtest=TestApplicationLayerTest`. Expected: `cannot find symbol: method activate()`.

- [ ] **Step 3: Implement** per Interfaces.

- [ ] **Step 4: Run the module's whole suite** — `./mvnw -ntp -o -pl vidocq-runtime/vidocq-runtime-core verify` (scratch
  repo). Expected: `BUILD SUCCESS`, every `VidocqAppLayer*Test` still green, `Tests run:` total = previous total + 16.

- [ ] **Step 5: Commit** — `feat(core): activate a test application layer as the installed layer`

---

### Task 4: Docs, full build, Sonar, pull request

**Files:**
- Modify: `vidocq-runtime/docs/en/modules/ROOT/pages/internals.adoc` — under `== Class loading — the Vauban application
  layer`, a subsection `=== The test layer`: what `TestApplicationLayer` does (one module from test output over main
  output, copy with a stamp, one layer per configuration, one active at a time, reads/opens for the test libraries),
  that it is internal to `vidocq-runtime-junit`, and that the startup report names its origin `test layer`.
- Modify: `vidocq-runtime/docs/en/modules/ROOT/pages/modules/vidocq-runtime-core.adoc` — one line in
  `== Responsibilities` pointing to that subsection.

- [ ] **Step 1: Write the docs.**
- [ ] **Step 2: Full build of what the branch changed** — `./mvnw -ntp verify` (gib, scratch repo). Expected: `BUILD
  SUCCESS`; a failure that only binds port 8080 while a local `vidocq dev` runs is environmental: note it in the PR.
- [ ] **Step 3: SonarQube branch analysis** (AGENTS.md command, modules `.,vidocq-runtime,vidocq-runtime/vidocq-runtime-core`),
  then read new issues and the gate; fix every new issue (watch `NonApiType`, S1192, S3776, coverage ≥ 80 % on new code).
- [ ] **Step 4: Commit the docs** — `docs(runtime): the test application layer`
- [ ] **Step 5: Push, open the PR** (`[WIP]` first, body with the two rulings of Global Constraints for the
  maintainer), remove `[WIP]` once `producer` is green, report ready. Do not merge.
