# BUG — Vidocq Parent

Tracking reproducible bugs in the parent POM of every project (`vidocq-parent`) and in the build it carries.
Vidocq workspace convention: short id, date, symptom, minimal repro, cause hypothesis, status.

---

## BUG-20261228-90 — IntelliJ IDEA's import of the monorepo cannot resolve the nine repackaged API projects

- **Date**: 2026-12-28
- **Status**: FIXED (`fix/intellij-import-snapshot-repository`)
- **Module**: `vidocq-parent` (`pom.xml`, new profile `intellij-import-snapshots`)
- **Symptom**: on a machine whose Maven settings declare no repository of Vidocq SNAPSHOTs, the first Maven sync of
  IntelliJ IDEA ends with `Cannot resolve io.vidocq.ravel:ravel-mp-config-api:0.6.0-SNAPSHOT`, and the same for
  `knock-mp-health-api`, `heisenberg-mp-ft-api`, `dirac-mp-metrics-api`, `cervantes-mp-jwt-api`,
  `cyrano-mp-rest-client-api` and the three `humboldt-otel-*` projects; every project that depends on one of them is
  red. "Try to run Maven import with -U" changes nothing. A machine that built the reactor once from a terminal, or
  whose settings declare a SNAPSHOT repository, does not see it.
- **Minimal reproduction**: from the monorepo root, with an empty settings file and an empty local repository,
  `./mvnw -s empty-settings.xml -Didea.maven.embedder.version=2026.3 -Dmaven.repo.local=<empty dir>
  -pl vidocq-components/vidocq-components-microprofile/dirac/dirac-core dependency:resolve` fails with
  `Could not resolve dependencies` (`empty-settings.xml` holds `<settings/>`).
- **Cause**: the repackaged API projects are in a profile `repackaged-api` of their brick, active only without
  `idea.maven.embedder.version`, so that IntelliJ does not import them as empty projects (`cb876d648`). The import then
  resolves their jars from a repository, and `vidocq-parent` declares `maven.vidocq.dev` as a plugin repository only.
- **Fix**: a profile `intellij-import-snapshots` of `vidocq-parent`, active on the same property, declares
  `maven.vidocq.dev/snapshots` and its mirror as repositories (SNAPSHOTs only). The reproduction above then passes and
  downloads `ravel-mp-config-api` and `dirac-mp-metrics-api` from `vidocq-snapshots`; `help:active-profiles` without
  the property does not list the profile, so a Maven build is unchanged.
- **Not checked**: an actual IntelliJ IDEA sync on a machine without the repository in its settings.
