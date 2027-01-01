/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.runtime.tooling;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Adds or removes extensions on a project: the dependency, the codegen bundle's processor path, the
 * {@code module-info.java} directives, and on add the settings of {@link ExtensionConfig}.
 * {@code vidocq extension add|remove} and {@code vidocq:add-extension|remove-extension} both run it, so either tool
 * makes the same edit (Vidocq/vidocq#314).
 */
public final class ExtensionEditor {

    private static final String POM_XML = "pom.xml";
    private static final String README = "README.md";
    private static final String RESOURCES = "src/main/resources/";
    private static final Pattern MODULE = Pattern.compile("\\bmodule\\s+([A-Za-z0-9_.]+)\\s*\\{");

    private ExtensionEditor() {}

    /**
     * What an edit did.
     *
     * @param succeeded         false when it stopped on an error, which was reported
     * @param pomChanged        whether {@code pom.xml} was rewritten
     * @param moduleInfoChanged whether {@code module-info.java} was rewritten
     */
    public record Outcome(boolean succeeded, boolean pomChanged, boolean moduleInfoChanged) {

        private static final Outcome FAILED = new Outcome(false, false, false);
    }

    /**
     * How the pom gets an extension.
     *
     * @param runtimeVersion  the version of its dependency and of its codegen path, none when {@code null}
     * @param byPlugin        whether the plugin puts the codegen bundle on the processor path itself
     * @param compilerVersion the version of a compiler plugin the edit declares, none when {@code null}
     */
    private record Wiring(String runtimeVersion, boolean byPlugin, String compilerVersion) {}

    /**
     * Adds ({@code add}) or removes {@code ids} on the project in {@code projectDir}. The dependency and the codegen
     * path carry no version when {@code vidocq-runtime-bom} versions them (a parent from 0.4.0, or an import of the
     * BOM, in the pom or in a parent). Otherwise they carry the runtime version the poms give, else
     * {@code defaultRuntimeVersion}: a parent before 0.4.0 manages Vidocq artifacts at {@code ${project.version}}, which
     * is the application's own version as soon as it declares one.
     */
    public static Outcome edit(Path projectDir, List<String> ids, boolean add, String defaultRuntimeVersion,
                               Reporter reporter) {
        Path pomPath = projectDir.resolve(POM_XML);
        if (!Files.isRegularFile(pomPath)) {
            reporter.error("No pom.xml in " + projectDir + " — run from a Vidocq project root.");
            return Outcome.FAILED;
        }
        String pom;
        String runtimeVersion;
        PomChain poms;
        try {
            ProjectFiles.requireInside(projectDir, pomPath);
            pom = Files.readString(pomPath);
            poms = PomChain.read(projectDir, PomChain.localRepository());
            runtimeVersion = ApplicationDoctor.dependencyVersion(poms, defaultRuntimeVersion);
        } catch (IOException e) {
            reporter.error("Could not read pom.xml: " + e.getMessage());
            return Outcome.FAILED;
        } catch (IllegalArgumentException e) {
            reporter.error(e.getMessage());
            return Outcome.FAILED;
        }
        // The plugin then wires the codegen bundles at build time, the indexer included (#339).
        boolean wiredByPlugin = PomDependencies.codegenWiredByPlugin(pom) || poms.codegenWired();
        Wiring wiring = new Wiring(runtimeVersion, wiredByPlugin, poms.compilerPluginVersion());
        boolean droppedInheritedPaths = !wiredByPlugin && PomEditor.dropsInheritedProcessorPaths(pom);
        ids = withCompanions(pom, canonical(ids, add, reporter), add, reporter);
        PomEditor.Result edited = editPomForEach(pom, ids, wiring, add, reporter);
        if (edited == null) {
            return Outcome.FAILED;
        }
        pom = edited.pom();
        boolean pomChanged = edited.changed();
        if (add && droppedInheritedPaths) {
            reportProcessorPathsMode(pom, reporter);
        }
        PomEditor.Result devServices = editDevServices(projectDir, pom, ids, add, poms, defaultRuntimeVersion,
                reporter);
        pom = devServices.pom();
        pomChanged |= devServices.changed();

        boolean moduleInfoChanged = updateModuleInfo(projectDir, ids, add, reporter);
        if (add) {
            // The settings each extension needs, once; a removal leaves the application's configuration alone.
            ExtensionConfig.update(projectDir, ids, appName(pom, projectDir), reporter);
        } else {
            ids.forEach(id -> releaseResourcePackages(projectDir, id, reporter));
        }
        if (pomChanged) {
            try {
                ProjectFiles.write(projectDir, pomPath, pom);
            } catch (IOException e) {
                reporter.error("Could not write pom.xml: " + e.getMessage());
                return new Outcome(false, false, moduleInfoChanged);
            }
        }
        return new Outcome(true, pomChanged, moduleInfoChanged);
    }

    /**
     * The pom with the dependency and the codegen path of each of {@code ids} added or removed; {@code null}, after an
     * error, when one names no extension, or a removed one to add.
     */
    private static PomEditor.Result editPomForEach(String pom, List<String> ids, Wiring wiring, boolean add,
                                                   Reporter reporter) {
        String edited = pom;
        boolean changed = false;
        for (String id : ids) {
            Optional<RemovedExtensions.Removed> removed = RemovedExtensions.named(id);
            if (add && removed.isPresent()) {
                reporter.error(id + " was removed in 1.0.0, no artifact provides it: " + removed.get().replacement()
                        + " replaces it (vidocq extension add " + removed.get().replacement() + ")");
                return null;
            }
            ExtensionCoordinate coordinate;
            try {
                coordinate = add ? KnownExtensions.resolve(id) : removable(id, reporter);
            } catch (IllegalArgumentException e) {
                reporter.error("Invalid extension id '" + id + "': " + e.getMessage());
                return null;
            }
            PomEditor.Result result = editPomFor(edited, id, coordinate, wiring, add, reporter);
            edited = result.pom();
            changed |= result.changed();
        }
        return new PomEditor.Result(edited, changed);
    }

    /**
     * The catalog ids {@code ids} name (Vidocq/vidocq#809): an id up to 0.4.0, {@code knock-health}, is now
     * {@code health-knock}, and {@code health} names it too, as no other id starts with it. Each change is noted.
     */
    private static List<String> canonical(List<String> ids, boolean add, Reporter reporter) {
        for (String id : ids) {
            String canonical = KnownExtensions.canonicalId(id);
            if (!canonical.equalsIgnoreCase(id.trim())) {
                reporter.note(id.trim() + " is " + canonical);
            }
        }
        List<String> named = KnownExtensions.canonicalIds(ids);
        if (add) {
            return named;
        }
        // A removed extension goes by its id of 0.5, which marks its lines in module-info.java (BUG-20270101-11).
        return named.stream()
                .map(id -> RemovedExtensions.named(id).map(RemovedExtensions.Removed::id).orElse(id))
                .distinct().toList();
    }

    /**
     * The coordinate to remove for {@code id}: that of a catalog extension, of a {@code groupId:artifactId}, or of an
     * extension the catalog no longer lists, as 1.0.0 removed it (BUG-20270101-11), which the output says.
     */
    private static ExtensionCoordinate removable(String id, Reporter reporter) {
        Optional<RemovedExtensions.Removed> removed = RemovedExtensions.named(id);
        if (removed.isEmpty()) {
            return KnownExtensions.resolve(id);
        }
        reporter.note(id + " was removed in 1.0.0: " + removed.get().replacement() + " replaces it (vidocq extension"
                + " add " + removed.get().replacement() + ")");
        return removed.get().coordinate();
    }

    /** The former ids of {@code id}, a catalog extension or a removed one. */
    private static List<String> formerIds(String id) {
        return RemovedExtensions.named(id).map(RemovedExtensions.Removed::formerIds)
                .orElseGet(() -> KnownExtensions.formerIds(id));
    }

    /** The project's artifactId, which names it in the settings an extension writes; else its directory's name. */
    private static String appName(String pom, Path projectDir) {
        String name = PomDependencies.artifactId(pom)
                .orElseGet(() -> projectDir.toAbsolutePath().normalize().getFileName().toString());
        // It is written into a settings file: nothing but the characters of an artifactId.
        return name.replaceAll("[^A-Za-z0-9._-]", "-");
    }

    /**
     * {@code ids} and the companions they bring or leave (BUG-20261030-25): on add, the catalog extensions that go
     * with the extensions the project will then declare; on remove, the declared companions whose pair breaks.
     */
    private static List<String> withCompanions(String pom, List<String> ids, boolean add, Reporter reporter) {
        Set<String> declared = new LinkedHashSet<>();
        for (ExtensionCoordinate coordinate : PomDependencies.parse(pom)) {
            declared.add(KnownExtensions.idOf(coordinate));
        }
        if (add) {
            List<String> all = new ArrayList<>();
            // What the project declares meets what it can: no second implementation of MicroProfile Config (#925).
            for (String id : KnownExtensions.withRequired(ids, declared)) {
                if (!ids.contains(id) && declared.contains(id)) {
                    continue;
                }
                if (!ids.contains(id)) {
                    reporter.note(id + " added too: " + neededBy(id, ids) + " needs " + whatItMeets(id, ids));
                }
                all.add(id);
            }
            declared.addAll(all);
            all.addAll(KnownExtensions.companions(declared));
            return List.copyOf(all);
        }
        List<String> all = new ArrayList<>(ids);
        Set<String> remaining = new LinkedHashSet<>(declared);
        ids.forEach(remaining::remove);
        reportRequired(ids, remaining, reporter);
        for (String id : remaining) {
            List<String> of = KnownExtensions.companionOf(id);
            if (!of.isEmpty() && !remaining.containsAll(of)) {
                all.add(id);
            }
        }
        return List.copyOf(all);
    }

    /** The extensions of {@code ids} that require {@code required}, joined for a message. */
    private static String neededBy(String required, List<String> ids) {
        return String.join(", ", ids.stream()
                .filter(id -> KnownExtensions.withRequired(List.of(id)).contains(required)).toList());
    }

    /**
     * What {@code added} is to the extensions of {@code ids} that need it, for a message: {@code it}, or an
     * implementation of the capability they require, which it meets as the default (#925).
     */
    private static String whatItMeets(String added, List<String> ids) {
        return ids.stream()
                .flatMap(id -> KnownExtensions.requiredExtensions(id).stream())
                .filter(KnownExtensions::isCapability)
                .filter(capability -> KnownExtensions.meets(added, capability))
                .findFirst()
                .map(capability -> "an implementation of " + capability)
                .orElse("it");
    }

    /**
     * On remove: an extension the removed ones required stays, as it works alone, and the output says how to drop it;
     * one a remaining extension requires is removed with a warning, as that extension then lacks it. The
     * implementation of a required capability is the application's choice: it stays without a word, and its removal
     * warns only when no remaining extension implements the capability (#925).
     */
    private static void reportRequired(List<String> removed, Set<String> remaining, Reporter reporter) {
        for (String id : removed) {
            for (String required : KnownExtensions.requiredExtensions(id)) {
                if (remaining.contains(required)) {
                    reporter.note(required + " stays, it works without " + id + ": `vidocq extension remove "
                            + required + "` drops it too");
                }
            }
            for (String other : remaining) {
                warnIfUnmet(id, other, remaining, reporter);
            }
        }
    }

    /** Warns when {@code other}, which stays, required what the removed {@code id} met and nothing remaining meets. */
    private static void warnIfUnmet(String id, String other, Set<String> remaining, Reporter reporter) {
        for (String required : KnownExtensions.requiredExtensions(other)) {
            boolean capability = KnownExtensions.isCapability(required);
            if (!capability && required.equals(id)) {
                reporter.warning(other + " needs " + id + ": without it, " + other
                        + " has nothing to read from unless the application provides it itself");
            } else if (capability && KnownExtensions.meets(id, required)
                    && remaining.stream().noneMatch(r -> KnownExtensions.meets(r, required))) {
                reporter.warning(other + " needs an implementation of " + required + ", which " + id
                        + " was: declare the extension of another one");
            }
        }
    }

    /**
     * The dev services of {@code ids} (BUG-20261031-05): on add, their provider on the plugin and in test scope with the
     * JUnit host, and the pool's JDBC driver, unless the configuration of the project in {@code projectDir} puts the
     * pool on another database (BUG-20270101-30); on remove, the providers no extension left needs.
     */
    private static PomEditor.Result editDevServices(Path projectDir, String pom, List<String> ids, boolean add,
                                                    PomChain poms, String defaultRuntimeVersion, Reporter reporter) {
        if (add) {
            List<String> served = DevServiceWiring.served(ids, projectDir);
            ids.stream().filter(id -> !served.contains(id)).forEach(id -> reporter.note("↳ No dev service for " + id
                    + ": its configured URL names another database."));
            return DevServiceWiring.wire(pom, served, poms, defaultRuntimeVersion, reporter);
        }
        List<String> remaining = PomDependencies.parse(pom).stream().map(KnownExtensions::idOf).toList();
        String edited = pom;
        for (String id : ids) {
            edited = DevServiceWiring.unwire(edited, id, remaining, reporter).pom();
        }
        return new PomEditor.Result(edited, !edited.equals(pom));
    }

    /**
     * Adds (or removes) the {@code module-info.java} directives of {@code ids}, when the project has one — the
     * module path needs them as much as the pom needs the dependency.
     *
     * @return whether the file changed
     */
    public static boolean updateModuleInfo(Path projectDir, List<String> ids, boolean add, Reporter reporter) {
        Path file = moduleInfo(projectDir);
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            ProjectFiles.requireInside(projectDir, file);
            String source = Files.readString(file);
            String updated = source;
            for (String id : KnownExtensions.canonicalIds(ids)) {
                updated = add
                        ? ModuleInfoEditor.add(updated, id, directives(projectDir, id, reporter)).source()
                        : removeDirectives(updated, id);
            }
            if (updated.equals(source)) {
                return false;
            }
            ProjectFiles.write(projectDir, file, updated);
            String added = opensLines(updated) > opensLines(source) ? "requires/opens for " : "requires for ";
            reporter.success("module-info.java updated",
                    (add ? added : "dropped ") + String.join(", ", KnownExtensions.canonicalIds(ids)));
            return true;
        } catch (IOException | IllegalArgumentException e) {
            reporter.warning("Could not update module-info.java: " + e.getMessage());
            return false;
        }
    }

    /**
     * {@code source} without the lines marked for {@code id}, nor those a CLI up to 0.4.0 marked with one of its former
     * ids (#809), nor a {@code requires} of its module.
     */
    private static String removeDirectives(String source, String id) {
        String module = KnownExtensions.moduleName(id)
                .or(() -> RemovedExtensions.named(id).map(RemovedExtensions.Removed::module)).orElse(null);
        String updated = ModuleInfoEditor.remove(source, id, module).source();
        for (String former : formerIds(id)) {
            updated = ModuleInfoEditor.remove(updated, former, null).source();
        }
        return updated;
    }

    /**
     * The directives {@code id} needs, the {@code opens} of the resource packages it reads included: their folders
     * are made to hold a file first, as the JVM refuses a module that opens a package it lacks (BUG-20261030-11,
     * BUG-20261031-03).
     */
    private static List<String> directives(Path projectDir, String id, Reporter reporter)
            throws IOException {
        for (String resourcePackage : KnownExtensions.resourcePackagesToOpen(id)) {
            keepResourcePackage(projectDir, resourcePackage, id, reporter);
        }
        return KnownExtensions.moduleDirectives(id, projectDir.resolve("src/main/resources"));
    }

    /**
     * Makes {@code src/main/resources/<resourcePackage>} a package of the module before any script is written: a
     * folder without a file creates none, and a hidden one does not count for the exploded module {@code vidocq dev}
     * runs. It gets a {@code README.md}, which the migration tools ignore; a folder holding a file is left as it is.
     */
    static void keepResourcePackage(Path projectDir, String resourcePackage, String id, Reporter reporter)
            throws IOException {
        String relative = RESOURCES + resourcePackage.replace('.', '/');
        Path dir = projectDir.resolve(relative);
        if (holdsAFile(dir)) {
            return;
        }
        ProjectFiles.requireInside(projectDir, dir);
        boolean open = openModule(projectDir);
        ProjectFiles.write(projectDir, dir.resolve(README), readme(resourcePackage, id, open));
        reporter.success("Created " + relative, "where " + id + " reads its files"
                + (open ? "" : "; opened in module-info.java"));
    }

    /** The {@code README.md} of a resource package of {@code id}, in an open module or not. */
    private static String readme(String resourcePackage, String id, boolean open) {
        String folder = resourcePackage.replace('.', '/');
        if (open) {
            return """
                    # %s

                    `%s` reads the files of this folder. The application's module is an open module, so it reaches \
                    them without any directive. Delete this README once the folder holds a script, if you like.
                    """.formatted(folder, id);
        }
        return """
                # %s

                `%s` reads the files of this folder. This README keeps the folder a package of the application's \
                module, which `module-info.java` opens (`opens %s;`): the JVM refuses a module that opens a package \
                without a file. Delete it once the folder holds a script, if you like.
                """.formatted(folder, id, resourcePackage);
    }

    /**
     * Takes back what {@link #keepResourcePackage} made for {@code id}, which was removed (BUG-20261205-24): a README
     * nobody changed, and the folders that leaves empty. Every other file is the application's: it stays, and the
     * output says so.
     */
    private static void releaseResourcePackages(Path projectDir, String id, Reporter reporter) {
        List<String> packages = RemovedExtensions.named(id).map(RemovedExtensions.Removed::resourcePackages)
                .orElseGet(() -> KnownExtensions.resourcePackagesToOpen(id));
        for (String resourcePackage : packages) {
            String relative = RESOURCES + resourcePackage.replace('.', '/');
            try {
                releaseResourcePackage(projectDir, id, resourcePackage, relative, reporter);
            } catch (IOException e) {
                reporter.warning("Could not clean " + relative + ": " + e.getMessage());
            }
        }
    }

    private static void releaseResourcePackage(Path projectDir, String id, String resourcePackage, String relative,
                                               Reporter reporter) throws IOException {
        Path dir = projectDir.resolve(relative);
        boolean opened = opens(projectDir, resourcePackage);
        if (generatedReadme(dir.resolve(README), resourcePackage, id) && (!opened || holdsAnotherFile(dir))) {
            Files.delete(dir.resolve(README));
            removeEmptyFolders(dir, projectDir.resolve(RESOURCES));
            if (!Files.exists(dir)) {
                reporter.success("Removed " + relative, "it held nothing but the README of " + id);
            }
        }
        if (Files.exists(dir)) {
            reporter.note(relative + " stays, with the files of the application"
                    + (opened || openModule(projectDir) ? "" : "; an extension that reads them needs `opens "
                    + resourcePackage + ";` in module-info.java"));
        }
    }

    /** Whether {@code readme} is one {@link #readme} wrote for {@code id}, or for a former id of it. */
    private static boolean generatedReadme(Path readme, String resourcePackage, String id) throws IOException {
        if (!Files.isRegularFile(readme)) {
            return false;
        }
        String text = Files.readString(readme).replace("\r\n", "\n");
        return Stream.concat(Stream.of(id), formerIds(id).stream())
                .anyMatch(name -> text.equals(readme(resourcePackage, name, true))
                        || text.equals(readme(resourcePackage, name, false)));
    }

    private static boolean holdsAnotherFile(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.anyMatch(f -> Files.isRegularFile(f) && !f.endsWith(README)
                    && !f.getFileName().toString().startsWith("."));
        }
    }

    /** Deletes {@code dir} and its parents below {@code root}, up to the first that is not empty. */
    private static void removeEmptyFolders(Path dir, Path root) throws IOException {
        for (Path folder = dir; !folder.equals(root); folder = folder.getParent()) {
            try (var entries = Files.list(folder)) {
                if (entries.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(folder);
        }
    }

    /** Whether the project's {@code module-info.java} has an {@code opens} of {@code resourcePackage}. */
    private static boolean opens(Path projectDir, String resourcePackage) throws IOException {
        Path file = moduleInfo(projectDir);
        return Files.isRegularFile(file) && Pattern.compile("\\bopens\\s+" + Pattern.quote(resourcePackage)
                + "\\s*(;|to\\b)").matcher(Files.readString(file)).find();
    }

    private static Path moduleInfo(Path projectDir) {
        return projectDir.resolve("src").resolve("main").resolve("java").resolve("module-info.java");
    }

    /** Whether the project's {@code module-info.java} declares an open module. */
    private static boolean openModule(Path projectDir) throws IOException {
        Path file = moduleInfo(projectDir);
        return Files.isRegularFile(file) && ModuleInfoEditor.isOpenModule(Files.readString(file));
    }

    private static boolean holdsAFile(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (var entries = Files.list(dir)) {
            return entries.anyMatch(f -> Files.isRegularFile(f) && !f.getFileName().toString().startsWith("."));
        } catch (IOException _) {
            return false;
        }
    }

    /** The {@code opens} lines of a {@code module-info.java}: an extension adds one for a resource package only. */
    private static long opensLines(String moduleInfo) {
        return moduleInfo.lines().filter(l -> l.strip().startsWith("opens ")).count();
    }

    /** The name a {@code module-info.java} declares, else null. */
    static String moduleName(String moduleInfo) {
        Matcher m = MODULE.matcher(moduleInfo);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Adds or removes one extension's dependency, with its codegen bundle's processor path unless the plugin wires
     * it; a removal takes a path written before that away all the same.
     */
    private static PomEditor.Result editPomFor(String pom, String id, ExtensionCoordinate coordinate, Wiring wiring,
                                               boolean add, Reporter reporter) {
        PomEditor.Result result = add
                ? PomEditor.add(pom, coordinate, wiring.runtimeVersion())
                : PomEditor.remove(pom, coordinate);
        PomEditor.Result apt = add && wiring.byPlugin()
                ? new PomEditor.Result(result.pom(), false)
                : editProcessorPath(result.pom(), id, wiring, add, reporter);
        if (result.changed()) {
            reporter.success((add ? "Added " : "Removed ") + id, coordinate.toString());
            if (add && !KnownExtensions.isKnown(id)) {
                reporter.note("↳ not in the Vidocq catalog — added as given; verify the coordinate.");
            }
        } else if (add) {
            reporter.note("• " + id + " already present — skipped.");
        } else {
            reporter.warning(id + " not found in pom.xml — skipped.");
        }
        return new PomEditor.Result(apt.pom(), result.changed() || apt.changed());
    }

    /**
     * Extensions shipping an APT codegen bundle need it on the compiler's annotationProcessorPaths, or
     * vidocq:checkpom fails the next build; removing the extension removes it too.
     */
    private static PomEditor.Result editProcessorPath(String pom, String id, Wiring wiring, boolean add,
                                                      Reporter reporter) {
        var codegen = KnownExtensions.codegenBundle(id);
        if (codegen.isEmpty()) {
            return new PomEditor.Result(pom, false);
        }
        PomEditor.Result apt = add
                ? PomEditor.addAnnotationProcessorPath(pom, codegen.get(), wiring.runtimeVersion(),
                        wiring.compilerVersion())
                : PomEditor.removeAnnotationProcessorPath(pom, codegen.get());
        if (apt.changed()) {
            reporter.success((add ? "Wired " : "Unwired ") + codegen.get().artifactId(), "annotationProcessorPaths");
        }
        return apt;
    }

    /**
     * Paths that replace the parent's drop the Vauban indexer (BUG-20261023-02); wiring a codegen bundle makes them
     * append, anything else only warns.
     */
    private static void reportProcessorPathsMode(String pom, Reporter reporter) {
        if (PomEditor.dropsInheritedProcessorPaths(pom)) {
            reporter.warning("annotationProcessorPaths replaces the parent's and so drops the Vauban indexer"
                    + " (vidocq-runtime-core-codegen): declare it with combine.children=\"append\".");
        } else {
            reporter.success("annotationProcessorPaths now appends to the parent's",
                    "keeps the Vauban indexer, vidocq-runtime-core-codegen");
        }
    }
}
