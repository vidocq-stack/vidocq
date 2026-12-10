# Vauban test round outputs (in-process `@VidocqTest`, PR 1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make a module's test output a complete superset of its main output for Vauban, so that an application
module made of `test-classes` over `classes` boots with every main and test bean, synthetic bean, enhancement and
frozen extension record, and prove that a `@Stereotype` declared in another module makes a test class a bean.

**Architecture:** vauban#101 already makes the test compilation (the "test round") write its line indexes as a
superset of the main ones, because `--patch-module` puts `test-classes` before `classes` and the test file hides the
main one. Two indexes are still left out with a warning: the synthetic metadata and the enhancement patch. This plan
merges them in the test round, then pins with tests two behaviours the in-process `@VidocqTest` relies on: a record
frozen over `[test output, main output]` and the stereotype route to a test bean.

**Tech Stack:** Java 25, javac annotation processing (`VaubanProcessor`), JUnit 6, Maven 3.10.0 (`./mvnw`).

**Spec:** `vidocq-runtime/docs/superpowers/specs/2026-12-10-in-process-vidocq-test-design.md`, §2 and §5 step 1.

## Global Constraints

- Branch from `origin/main` in its own worktree (`BRANCH=feat/vauban-test-round-outputs BASE=origin/main mani run
  wt-add -p vidocq`): this is a change under `vauban/`, its own pull request, with its own tests in `vauban/`
  reproducing the problem without the runtime (AGENTS.md).
- Pull request title: `[VAUBAN] fix(processor): merge the synthetic metadata and the enhancement patch in the test
  round (BUG-<id>)`, `[WIP]` first until green.
- TDD: each behaviour starts as a red test.
- Commits `git commit -S -s`, Conventional Commits in English, ending with
  `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- New files take the licence header of a sibling file byte for byte.
- No new dependency. No reflection added.
- Never install into `~/.m2`: build with `-Dmaven.repo.local=<scratch>/m2 -Dmaven.repo.local.tail=$HOME/.m2/repository`
  or stop at `verify`.
- Before the first push: the local SonarQube branch analysis (AGENTS.md "Code quality"), no new issue, new code
  coverage ≥ 80 %.
- A pull request runs no TCK: dispatch `TCK nightly` on the branch with `VAUBAN` and report its result in the pull
  request before calling it ready. The maintainer merges.

## Review Focus

- A test round that writes synthetic metadata while the main round wrote none: the test file is kept as is (no
  merge, no warning) — Task 1 test `aTestRoundAloneKeepsItsSyntheticMetadata`.
- Both rounds declare synthetic beans: indexes of the merged file are contiguous from 0 and no main bean is lost
  (`bean.0..n-1` main, then test) — Task 1 test `bothRoundsSyntheticBeansAreRenumbered`.
- `startExtension.*` keys present in both rounds for the same extension: values are unioned, not overwritten —
  Task 1 test `startExtensionKeysAreUnioned`.
- The same class carries additions in both enhancement patches: the merged list keeps both, without duplicates —
  Task 2 test `sameClassAdditionsAreUnioned`.
- A stale merged file from an earlier build: recompiling the test round twice gives the same file (merge is
  idempotent) — Task 1 test `mergingTwiceGivesTheSameFile`.

---

### Task 1: Merge the synthetic metadata in the test round

**Files:**
- Create: `vauban/vauban-processor/src/main/java/io/vidocq/vauban/processor/TestRoundIndexMerge.java`
- Modify: `vauban/vauban-processor/src/main/java/io/vidocq/vauban/processor/VaubanProcessor.java`
  (`MERGED_INDEXES`/`UNMERGED_INDEXES` near line 1254, `mergeMainRoundIndexes()` near line 1267)
- Test: `vauban/vauban-processor/src/test/java/io/vidocq/vauban/processor/TestRoundIndexMergeTest.java`
- Test: `vauban/vauban-processor/src/test/java/io/vidocq/vauban/processor/apt/TestRoundProviderTest.java`
- Modify: `vauban/BUG.md` (new entry)

(`vauban/` stands for `vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban/`.)

**Interfaces:**
- Produces: `final class TestRoundIndexMerge` (package-private, no state) with
  `static java.util.Properties mergeSynthetic(java.util.Properties main, java.util.Properties round)`.

- [ ] **Step 1: Log the bug.** Add an entry to `vauban/BUG.md` (id: check the `BUG.md` of open branches first, and
  any range VIDOCQ gave this session): symptom "a test compilation that writes `vauban-synthetic-metadata.properties`
  or `vauban-enhancements.properties` next to the main one hides the main one when the tests run: main synthetic
  beans and enhancements vanish; the processor only warns (vauban#101)", repro = the Task 1 step 5 test, status open.

- [ ] **Step 2: Write the failing unit tests** in `TestRoundIndexMergeTest`:

```java
@Test void bothRoundsSyntheticBeansAreRenumbered() {
    var main = props("bean.0.beanClass", "a.Main0", "bean.1.beanClass", "a.Main1", "observer.0.eventType", "a.E");
    var round = props("bean.0.beanClass", "a.Test0", "observer.0.eventType", "a.T");
    var merged = TestRoundIndexMerge.mergeSynthetic(main, round);
    assertEquals("a.Main0", merged.getProperty("bean.0.beanClass"));
    assertEquals("a.Main1", merged.getProperty("bean.1.beanClass"));
    assertEquals("a.Test0", merged.getProperty("bean.2.beanClass"));
    assertEquals("a.E", merged.getProperty("observer.0.eventType"));
    assertEquals("a.T", merged.getProperty("observer.1.eventType"));
}
@Test void startExtensionKeysAreUnioned() {
    var main = props("startExtension.x.Ext", "a.One");
    var round = props("startExtension.x.Ext", "a.Two,a.One");
    assertEquals(Set.of("a.One", "a.Two"),
        Set.of(TestRoundIndexMerge.mergeSynthetic(main, round).getProperty("startExtension.x.Ext").split(",")));
}
@Test void mergingTwiceGivesTheSameFile() { /* merge(main, merge(main, round)) equals merge(main, round) */ }
```

  A `bean.N.startExtension` sub-key moves with its bean. The idempotence test needs the merge to recognise main
  entries already present in `round` (compare each bean's and observer's full key set without its index).

- [ ] **Step 3: Run them, expect FAIL** (class does not exist):
  `./mvnw -ntp -pl <vauban path>/vauban-processor -am verify -Dtest=TestRoundIndexMergeTest -Dsurefire.failIfNoSpecifiedTests=false`
  then read "Tests run" in the module summary (not "BUILD SUCCESS" alone).

- [ ] **Step 4: Implement `mergeSynthetic`**: main entries keep their indexes; round entries not already present
  (by their index-free content) follow, renumbered per prefix (`bean.`, `observer.`); `startExtension.*` values are
  the union in main-then-round order; other keys: round wins. Run step 3 again: PASS.

- [ ] **Step 5: Write the failing compile test** in `TestRoundProviderTest`:
  `theTestRoundSyntheticMetadataCarriesTheMainOnes` — main round and test round each compile a build compatible
  extension that registers one synthetic bean (copy the extension fixture style of `apt/BceCompileTimeTest`, one per
  round, distinct bean classes); assert the test output's `META-INF/vauban-synthetic-metadata.properties`
  `bean.*.beanClass` values contain both classes, and the compilation printed no `which is not merged` warning.
  Also `aTestRoundAloneKeepsItsSyntheticMetadata`: main round without extension, test round with one: the test file
  equals what the round wrote. Run: FAIL on the first.

- [ ] **Step 6: Wire it.** In `VaubanProcessor`, move `SyntheticMetadataSerializer.METADATA_PATH` from
  `UNMERGED_INDEXES` to a merge through `TestRoundIndexMerge.mergeSynthetic` in `mergeMainRoundIndexes()`, written
  back with the same writer the processor uses for that file (sorted properties text). Run the compile tests and
  the whole `TestRoundProviderTest`: PASS.

- [ ] **Step 7: Commit** `fix(processor): merge the main synthetic metadata into the test round's (BUG-<id>)`.

### Task 2: Merge the enhancement patch in the test round

**Files:**
- Modify: `vauban/vauban-processor/src/main/java/io/vidocq/vauban/processor/TestRoundIndexMerge.java`
- Modify: `vauban/vauban-processor/src/main/java/io/vidocq/vauban/processor/VaubanProcessor.java`
- Test: `TestRoundIndexMergeTest`, `apt/TestRoundProviderTest`

**Interfaces:**
- Consumes: `EnhancementPatchSerializer.read(InputStream)` / `write(Map<String, List<AnnotationInfo>>, OutputStream)`
  (`vauban-core`, `io.vidocq.vauban.core.extensions`).
- Produces: `static Map<String, List<AnnotationInfo>> mergeEnhancements(Map<String, List<AnnotationInfo>> main,
  Map<String, List<AnnotationInfo>> round)` in `TestRoundIndexMerge`.

- [ ] **Step 1: Failing unit tests**: `classesOfBothRoundsAreKept` (main `a.A`, round `a.B` → both keys),
  `sameClassAdditionsAreUnioned` (same key in both, lists concatenated main first, duplicates by `equals` removed).
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement `mergeEnhancements`** (a `LinkedHashMap`, main first). Run: PASS.
- [ ] **Step 4: Failing compile test** `theTestRoundEnhancementPatchCarriesTheMainOnes` in `TestRoundProviderTest`:
  an `@Enhancement` extension in each round adding an annotation to a class of that round; the test output's
  `META-INF/vauban-enhancements.properties` read back has both classes; no `which is not merged` warning.
- [ ] **Step 5: Wire it** in `mergeMainRoundIndexes()`; `UNMERGED_INDEXES` and its warning are now empty: remove
  them. Run `TestRoundProviderTest` and the whole `vauban-processor` module: PASS.
- [ ] **Step 6: Commit** `fix(processor): merge the main enhancement patch into the test round's (BUG-<id>)`.

### Task 3: A record frozen over the test output is found for that deployment

Characterisation first: this may already hold. If the test is green at once, keep it as the guard and say so in
the pull request; if red, fix in `ExtensionFreezer`/`FrozenExtensions` within this task.

**Files:**
- Test: `vauban/vauban-maven-plugin/src/test/java/io/vidocq/vauban/maven/generate/ExtensionFreezerTest.java`
  (fixtures next to the existing `frozen/` ones)

**Interfaces:**
- Consumes: `ExtensionFreezer.freeze(List<Path> deploymentPath, ClassLoader shared, Path output,
  Collection<String> startExtensions)`, `FrozenExtensions.find(ClassLoader, String)`.

- [ ] **Step 1: Write the test** `aRecordFrozenOverTheTestOutputServesTheTestDeployment`, after the pattern of
  `onlyTheDeploymentIsScanned`: a main output with a bean and an extension, a test output with one more bean (its
  `vauban-beans.list` a superset, as the processor writes it); freeze `[main]` into `main`, then
  `[test, main]` into `test`. Assert: a container started on `[test, main]` reports its extensions frozen (no
  extension ran at start) and sees the test bean; a container started on `[main]` alone still uses the main record.
- [ ] **Step 2: Run it.** Green: go to step 4. Red: step 3.
- [ ] **Step 3: Fix** where the record is looked up or fingerprinted so that both assertions hold; run again: PASS.
- [ ] **Step 4: Commit** `test(maven-plugin): a record frozen over the test output serves the test deployment`
  (or `fix(...)` with the BUG id when step 3 changed code).

### Task 4: A stereotype declared in another module makes a test class a bean

Characterisation first, as in Task 3.

**Files:**
- Test: `vauban/vauban-processor/src/test/java/io/vidocq/vauban/processor/apt/TestRoundProviderTest.java`

- [ ] **Step 1: Write the test** `aStereotypeFromAnotherModuleMakesATestClassABean`: compile a "library" with
  `@Stereotype @Dependent @Retention(RUNTIME) @Target(TYPE) public @interface InProcess {}` into `lib-classes`;
  compile the main round (a bean) with `lib-classes` on the class path; compile the test round with both, a class
  `GreeterTest` annotated `@InProcess` with an `@Inject Greeter greeter;` field. Assert the test output's
  `vauban-beans.list` lists `com.acme.app.GreeterTest`, and `_VaubanComponentsTests.class` exists. Same compile
  helper as the other tests, extended with a list of extra class-path entries.
- [ ] **Step 2: Run it.** Green: step 4. Red: step 3.
- [ ] **Step 3: Fix** stereotype discovery for an annotation read from a class file (not a source of this
  compilation), with a `BUG.md` entry; run again: PASS.
- [ ] **Step 4: Commit.**

### Task 5: Documentation, quality gate, pull request

**Files:**
- Modify: `vauban/docs/en/modules/ROOT/pages/usage.adoc` (the vauban#101 section near lines 470-490)
- Modify: `vauban/docs/en/modules/ROOT/pages/whats-new.adoc`
- Modify: `vauban/BUG.md` (status fixed, with the commits)

- [ ] **Step 1: Docs.** In `usage.adoc`, replace the sentence saying the synthetic metadata and the enhancement
  patch "are not merged: a test compilation that writes one next to a main one gets a warning" with what is now
  true: every index the test compilation writes holds the main one's content, so the test output alone describes
  the whole module; name the two files. Add one paragraph: a deployment frozen over the test output first
  (`[test-classes, classes]`) keeps its own record there, and the main record stays for the packaged application.
  Add a line to `whats-new.adoc`. Check the Antora cross-references still resolve (no `xref` to removed text).
- [ ] **Step 2: Full module build**: `./mvnw -ntp -Dmaven.repo.local=<scratch>/m2
  -Dmaven.repo.local.tail=$HOME/.m2/repository verify` from the worktree root (gitflow-incremental-builder builds
  `vauban` and its dependents). Expected: BUILD SUCCESS, read the test counts.
- [ ] **Step 3: SonarQube branch analysis** (AGENTS.md commands, `-pl` = the changed modules and their aggregators);
  fix every new issue, check new-code coverage per changed file.
- [ ] **Step 4: Push, open the pull request** `[WIP] [VAUBAN] fix(processor): …`, body with the BUG id, the
  characterisation results of Tasks 3 and 4, and the link to the design. Dispatch `TCK nightly` on the branch with
  `VAUBAN`.
- [ ] **Step 5: When CI, SonarQube and the TCK are green**, drop `[WIP]` and report the pull request ready to the
  maintainer. Do not merge.
