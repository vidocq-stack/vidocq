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
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What a Maven project needs to start as a Vidocq application, besides its extensions (Vidocq/vidocq#938): the plugin,
 * the name of its module, the runtime and a {@code module-info.java}. {@code vidocq create} writes them; a project that
 * existed before lacks them, and {@link ProjectDoctor} reports and repairs each one here.
 */
final class ApplicationDoctor {

    static final String MAIN_MODULE = "vidocq.mainModule";
    static final ExtensionCoordinate CORE = new ExtensionCoordinate("io.vidocq.runtime", "vidocq-runtime-core");
    static final String MODULE_INFO = "src/main/java/module-info.java";

    private static final String APPLICATION_CHECK = "Application";
    private static final String PLUGIN_CHECK = "Maven plugin";
    private static final String MAIN_MODULE_CHECK = "Main module";
    private static final String CORE_CHECK = "Runtime core";
    private static final String JAVA_ROOT = "src/main/java";
    private static final String PLUGIN = DevServiceWiring.PLUGIN.artifactId();

    private ApplicationDoctor() {}

    // -------------------------------------------------------------------------
    // Checks
    // -------------------------------------------------------------------------

    /** The checks of the poms; {@code resolved} tells whether the runtime comes through another dependency. */
    static List<Diagnostic> check(PomChain poms, DoctorFacts.Extensions resolved) {
        if (poms.pomPackaging()) {
            return List.of(Diagnostic.ok(APPLICATION_CHECK,
                    "none in a pom project: run the doctor in the module of the application"));
        }
        Optional<String> user = poms.libraryOf();
        if (user.isPresent()) {
            return List.of(Diagnostic.ok(APPLICATION_CHECK,
                    "a library of " + user.get() + ": run the doctor in the module of the application"));
        }
        return List.of(checkPlugin(poms), checkMainModule(poms), checkCore(poms, resolved));
    }

    private static Diagnostic checkPlugin(PomChain poms) {
        if (poms.declaresPlugin()) {
            return Diagnostic.ok(PLUGIN_CHECK, PLUGIN + " declared in <build><plugins>");
        }
        return missing(poms, PLUGIN_CHECK, PLUGIN + " is not declared in <build><plugins>",
                "vidocq dev and vidocq run fail with \"No plugin found for prefix 'vidocq'\", and the build generates"
                        + " no code: declare it with <extensions>true</extensions>, as vidocq create does.");
    }

    private static Diagnostic checkMainModule(PomChain poms) {
        return poms.mainModule().map(module -> Diagnostic.ok(MAIN_MODULE_CHECK, module))
                .orElseGet(() -> missing(poms, MAIN_MODULE_CHECK, MAIN_MODULE + " is not set",
                        "vidocq dev and vidocq run fail with \"The parameters 'mainModule' ... are missing or"
                                + " invalid\": set it in <properties> to the name module-info.java declares."));
    }

    /** A failure {@code --fix} repairs; a warning when a parent that may give it could not be read. */
    private static Diagnostic missing(PomChain poms, String name, String detail, String hint) {
        return poms.unread().map(parent -> Diagnostic.warn(name, detail + " here, and its parent " + parent
                        + " is neither on the disk nor in the local Maven repository",
                        "Build the project once, so that Maven downloads the parent, then run the doctor again. If the"
                                + " parent does not give it: " + hint))
                .orElseGet(() -> Diagnostic.fail(name, detail, hint).asFixable());
    }

    private static Diagnostic checkCore(PomChain poms, DoctorFacts.Extensions resolved) {
        String artifact = CORE.artifactId();
        if (poms.declaresAtRunTime(CORE)) {
            return Diagnostic.ok(CORE_CHECK, artifact + " declared in the dependencies");
        }
        if (resolved.runtimeCore()) {
            return Diagnostic.ok(CORE_CHECK, artifact + " comes through another dependency");
        }
        String hint = "The start fails with \"Module io.vidocq.runtime.core not found\": ";
        Optional<String> scope = poms.ownScope(CORE);
        if (scope.isPresent()) {
            return Diagnostic.fail(CORE_CHECK, artifact + " is in " + scope.get() + " scope",
                    hint + "remove its <scope>, as the application needs it to run.");
        }
        String detail = artifact + " is not in the runtime dependencies";
        String declare = hint + "declare " + CORE + ", as vidocq create does.";
        return (resolved.error() == null ? Diagnostic.fail(CORE_CHECK, detail, declare)
                : Diagnostic.warn(CORE_CHECK, artifact + " is not declared, and the dependencies could not be resolved to"
                        + " tell whether another one brings it", declare)).asFixable();
    }

    /** The check of a project without a {@code module-info.java}, named {@code name}. */
    static Diagnostic checkNoModuleInfo(String name, ProjectDoctor.Facts facts) {
        PomChain poms = facts.poms();
        if (poms.pomPackaging()) {
            return Diagnostic.ok(name, "no module in a pom project");
        }
        String detail = "no " + MODULE_INFO;
        if (!poms.application()) {
            return Diagnostic.warn(name, detail, "Vidocq runs an application and its libraries as Java modules: declare"
                    + " one, or the JVM derives its name from the jar's.");
        }
        if (startsADependency(facts)) {
            return Diagnostic.ok(name, "no source, and " + poms.mainModule().orElseThrow() + " is the module to start");
        }
        String hint = "Vidocq runs an application as a Java module: without it, the start does not find the module "
                + MAIN_MODULE + " names.";
        String stray = facts.sources().withoutPackage();
        if (stray != null) {
            return Diagnostic.fail(name, detail + ", and " + stray + " is in no package", hint
                    + " A Java module holds no class without a package: move " + stray
                    + " to one, then run the doctor with its fix.");
        }
        return Diagnostic.fail(name, detail, hint + " Declare one, as vidocq create does.").asFixable();
    }

    /** Whether the project only launches a module its dependencies bring: it has no source, and says which. */
    private static boolean startsADependency(ProjectDoctor.Facts facts) {
        return facts.sources().empty() && facts.poms().mainModule().isPresent();
    }

    /**
     * What the project lacks to be an application, of what its poms and sources tell alone; empty for a library, a
     * parent, and a project whose only gap is the runtime, which another dependency may bring.
     */
    static List<String> lacking(ProjectDoctor.Facts facts) {
        PomChain poms = facts.poms();
        if (!poms.application() || poms.unread().isPresent()) {
            return List.of();
        }
        List<String> lacking = new ArrayList<>();
        if (!poms.declaresPlugin()) {
            lacking.add(PLUGIN);
        }
        if (poms.mainModule().isEmpty()) {
            lacking.add(MAIN_MODULE);
        }
        if (facts.moduleInfo() == null && !startsADependency(facts)) {
            lacking.add("module-info.java");
        }
        if (!lacking.isEmpty() && !poms.declaresAtRunTime(CORE)) {
            lacking.add(CORE.artifactId());
        }
        return lacking;
    }

    // -------------------------------------------------------------------------
    // Fix
    // -------------------------------------------------------------------------

    /**
     * Writes what the checks report as fixable. {@code resolved} is asked only when the poms do not declare the
     * runtime, as it may run Maven.
     *
     * @return whether it changed a file
     */
    static boolean fix(Path projectDir, ProjectDoctor.Facts facts, String defaultRuntimeVersion,
                       Supplier<DoctorFacts.Extensions> resolved, Reporter reporter) throws IOException {
        PomChain poms = facts.poms();
        if (!poms.application()) {
            return false;
        }
        boolean wroteModuleInfo = false;
        Optional<String> module = Optional.ofNullable(facts.moduleInfo()).map(ExtensionEditor::moduleName);
        if (facts.moduleInfo() == null && !startsADependency(facts)) {
            module = moduleToWrite(facts, reporter);
            if (module.isPresent()) {
                writeModuleInfo(projectDir, module.get(), facts.sources().empty(), reporter);
                wroteModuleInfo = true;
            }
        }
        String pom = facts.pom();
        if (poms.unread().isEmpty()) {
            pom = withPlugin(pom, poms, defaultRuntimeVersion, reporter);
            if (poms.mainModule().isEmpty() && module.isPresent()) {
                pom = PomEditor.addProperty(pom, MAIN_MODULE, module.get()).pom();
                reporter.success("Set " + MAIN_MODULE, module.get());
            }
        }
        if (!poms.declaresAtRunTime(CORE) && poms.ownScope(CORE).isEmpty() && !resolved.get().runtimeCore()) {
            pom = PomEditor.add(pom, CORE, dependencyVersion(poms, defaultRuntimeVersion)).pom();
            reporter.success("Added " + CORE.artifactId(), "the runtime, which starts the application");
        }
        if (pom.equals(facts.pom())) {
            return wroteModuleInfo;
        }
        Files.writeString(projectDir.resolve("pom.xml"), pom);
        return true;
    }

    /** The version of a Vidocq dependency or processor path: none when the BOM gives it, else the project's. */
    static String dependencyVersion(PomChain poms, String defaultRuntimeVersion) {
        return poms.versionsManaged() ? null
                : poms.runtimeVersion().or(poms::vidocqVersion).orElse(defaultRuntimeVersion);
    }

    /**
     * {@code pom} with the plugin declared as a build extension, unless it is. The plugin then wires the codegen
     * bundles: the paths {@code vidocq extension add} wrote while the pom lacked it go away.
     */
    private static String withPlugin(String pom, PomChain poms, String defaultRuntimeVersion, Reporter reporter) {
        if (poms.declaresPlugin()) {
            return pom;
        }
        String edited = pom;
        List<ExtensionCoordinate> bundles = Stream.concat(Stream.of(ProjectDoctor.INDEXER), KnownExtensions.catalog()
                .stream().flatMap(e -> KnownExtensions.codegenBundle(e.id()).stream())).toList();
        for (ExtensionCoordinate bundle : bundles) {
            edited = PomEditor.removeAnnotationProcessorPath(edited, bundle).pom();
        }
        String version = poms.managesPluginVersion() ? null : poms.vidocqVersion().orElse(defaultRuntimeVersion);
        reporter.success("Declared " + PLUGIN, "vidocq dev, the code generation and the distribution");
        return PomEditor.addPlugin(edited, DevServiceWiring.PLUGIN, version, !poms.managesPluginExtensions()).pom();
    }

    /** The name of the module to write; empty, with a warning, when the sources cannot be a module. */
    private static Optional<String> moduleToWrite(ProjectDoctor.Facts facts, Reporter reporter) {
        String stray = facts.sources().withoutPackage();
        if (stray != null) {
            reporter.warning(MODULE_INFO + " not written: " + stray + " is in no package, and a Java module holds no"
                    + " class without one. Move it to a package, then run the fix again.");
            return Optional.empty();
        }
        return Stream.concat(facts.poms().mainModule().stream(), derivedNames(facts))
                .filter(ProjectSpec::isPackageName).findFirst();
    }

    /**
     * The names to choose from, the last one always valid: the package the sources share, else the groupId and the
     * artifactId, as {@code vidocq create} names a module, without what a Java name does not take.
     */
    private static Stream<String> derivedNames(ProjectDoctor.Facts facts) {
        String groupId = facts.poms().groupId().filter(ProjectSpec::isPackageName)
                .orElse(ProjectSpec.DEFAULT_GROUP_ID);
        String artifactId = PomDependencies.artifactId(facts.pom()).orElse("");
        return Stream.concat(facts.sources().commonPackage().stream(), Stream.of(
                groupId + "." + artifactId.replace('-', '.'),
                groupId + "." + artifactId.replaceAll("\\W", ""),
                groupId + ".app"));
    }

    private static void writeModuleInfo(Path projectDir, String module, boolean noSource, Reporter reporter)
            throws IOException {
        Files.createDirectories(projectDir.resolve(JAVA_ROOT));
        Files.writeString(projectDir.resolve(MODULE_INFO), "module " + module + " {\n}\n");
        reporter.success("Wrote module-info.java", "module " + module);
        if (!noSource) {
            reporter.note("↳ a module reads only what it requires: if javac now says that a package is not visible, add"
                    + " the `requires` it names.");
        }
    }
}
