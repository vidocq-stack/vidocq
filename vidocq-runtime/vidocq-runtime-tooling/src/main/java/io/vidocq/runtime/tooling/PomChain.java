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

import io.vidocq.runtime.tooling.PomConverter.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The pom of a project and the poms it inherits from, the project's first: what {@link ProjectDoctor} looks for in the
 * project may be given by a parent (Vidocq/vidocq#938). A parent is read where Maven finds it, at its
 * {@code <relativePath>} or in the local repository; {@code vidocq-runtime-parent} ends the chain, as what it gives is
 * known. A {@code <profile>} counts as the pom itself: a project that keeps its Vidocq build in a profile does so on
 * purpose.
 *
 * <p>It is not the effective model: no interpolation, and what two poms declare is not merged.</p>
 */
public final class PomChain {

    private static final String POM_XML = "pom.xml";
    private static final String PROJECT = "project";
    private static final String BUILD = "build";
    private static final String PLUGINS = "plugins";
    private static final String PLUGIN = "plugin";
    private static final String DEPENDENCIES = "dependencies";
    private static final String DEPENDENCY = "dependency";
    private static final String VERSION = "version";
    private static final String EXTENSIONS = "extensions";
    private static final String GROUP_ID = "groupId";
    private static final String ARTIFACT_ID = "artifactId";
    /** The one {@code vidocq-runtime-parent} and the plugin give an application. */
    static final String COMPILER_PLUGIN_VERSION = "3.15.0";
    private static final String RUNTIME_GROUP = "io.vidocq.runtime";
    /** The scopes whose artifacts the application has when it runs. */
    private static final Set<String> RUN_TIME_SCOPES = Set.of("compile", "runtime");
    /** More parents than any build has: the end of a chain that loops. */
    private static final int MAX_POMS = 20;

    private final List<String> poms;
    private final String unread;
    private final String dependent;

    private PomChain(List<String> poms, String unread, String dependent) {
        this.poms = List.copyOf(poms);
        this.unread = unread;
        this.dependent = dependent;
    }

    /** An element of one of the poms. */
    private record Declared(String pom, Element element) {

        /** The text of the child {@code name}, or {@code null} when there is none or it is blank. */
        String text(String name) {
            String text = PomConverter.childText(pom, element, name);
            return text == null || text.isBlank() ? null : text;
        }

        boolean is(ExtensionCoordinate coordinate) {
            return coordinate.artifactId().equals(text(ARTIFACT_ID)) && coordinate.groupId().equals(text(GROUP_ID));
        }

        Stream<Declared> children(String name) {
            return PomConverter.children(pom, element).stream().filter(e -> name.equals(e.name()))
                    .map(e -> new Declared(pom, e));
        }
    }

    // -------------------------------------------------------------------------
    // Reading
    // -------------------------------------------------------------------------

    /** The chain of the project in {@code projectDir}, whose parents may be in {@code localRepository}. */
    static PomChain read(Path projectDir, Path localRepository) throws IOException {
        Path own = projectDir.resolve(POM_XML).toAbsolutePath().normalize();
        List<String> poms = new ArrayList<>(List.of(Files.readString(own)));
        List<Path> files = new ArrayList<>(List.of(own));
        Optional<PomDependencies.Parent> parent = parentToRead(poms.getFirst());
        while (parent.isPresent() && poms.size() < MAX_POMS) {
            Path file = parentFile(files.getLast(), poms.getLast(), parent.get(), localRepository);
            Optional<String> pom = readable(file);
            if (pom.isEmpty()) {
                break;
            }
            files.add(file);
            poms.add(pom.get());
            parent = parentToRead(pom.get());
        }
        String unread = parent.map(p -> p.groupId() + ":" + p.artifactId() + ":" + p.version()).orElse(null);
        return new PomChain(poms, unread, dependent(own, poms.getFirst(), files));
    }

    /** The parent of {@code pom}, unless it is Vidocq's own, which is known. */
    private static Optional<PomDependencies.Parent> parentToRead(String pom) {
        return PomDependencies.runtimeVersion(pom).isPresent() ? Optional.empty() : PomDependencies.parent(pom);
    }

    /** Where Maven looks for {@code parent}: its {@code <relativePath>} when that pom is the parent, else the repository. */
    private static Path parentFile(Path file, String pom, PomDependencies.Parent parent, Path localRepository) {
        String relative = PomConverter.topLevel(pom, "parent")
                .map(p -> PomConverter.childText(pom, p, "relativePath")).orElse(null);
        if (relative == null || !relative.isEmpty()) {
            Path candidate = pomAt(file.resolveSibling(relative == null ? "../" + POM_XML : relative).normalize());
            if (readable(candidate).flatMap(PomDependencies::artifactId).filter(parent.artifactId()::equals).isPresent()) {
                return candidate;
            }
        }
        return localRepository.resolve(parent.groupId().replace('.', '/')).resolve(parent.artifactId())
                .resolve(parent.version()).resolve(parent.artifactId() + "-" + parent.version() + ".pom");
    }

    /**
     * The text of another project's pom; empty when there is none or it is no XML, as only the project's own pom is the
     * doctor's subject. What is read in it is ASCII: another encoding than UTF-8 changes nothing.
     */
    private static Optional<String> readable(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String pom = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            PomDependencies.parent(pom); // parses it
            PomDependencies.artifactId(pom);
            return Optional.of(pom);
        } catch (IOException | IllegalArgumentException _) {
            return Optional.empty();
        }
    }

    /** The pom {@code path} names, as a {@code <relativePath>} or a {@code <module>} does: a file or its directory. */
    private static Path pomAt(Path path) {
        return Files.isDirectory(path) ? path.resolve(POM_XML) : path;
    }

    /**
     * The artifactId of a module that depends on the project {@code own}, in a build that has both: one of the parents
     * on the disk, or the directory above, lists them.
     */
    private static String dependent(Path own, String ownPom, List<Path> parents) {
        Optional<String> artifactId = PomDependencies.artifactId(ownPom);
        if (artifactId.isEmpty()) {
            return null;
        }
        List<Path> modules = new ArrayList<>();
        for (Path parent : parents.subList(1, parents.size())) {
            collectModules(parent, modules);
        }
        collectModules(own.resolveSibling("../" + POM_XML).normalize(), modules);
        for (Path module : modules) {
            String pom = module.equals(own) ? "" : readable(module).orElse("");
            if (runTimeDependencies(pom).anyMatch(d -> artifactId.get().equals(d.text(ARTIFACT_ID)))) {
                return PomDependencies.artifactId(pom).orElseGet(() -> own.getParent().relativize(module).toString());
            }
        }
        return null;
    }

    /** Adds the poms of the modules {@code aggregator} lists, and of theirs, to {@code modules}. */
    private static void collectModules(Path aggregator, List<Path> modules) {
        String pom = readable(aggregator).orElse("");
        for (Declared module : declaredIn(pom, "modules", "module").toList()) {
            Path file = pomAt(aggregator.resolveSibling(PomConverter.text(pom, module.element())).normalize());
            if (Files.isRegularFile(file) && !modules.contains(file)) {
                modules.add(file);
                collectModules(file, modules);
            }
        }
    }

    /** The local repository of Maven: {@code maven.repo.local}, else what {@code ~/.m2} says. */
    static Path localRepository() {
        String property = System.getProperty("maven.repo.local");
        return property != null && !property.isBlank() ? Path.of(property)
                : localRepository(Path.of(System.getProperty("user.home"), ".m2"));
    }

    /** The local repository {@code settings.xml} names in {@code mavenHome}, else its {@code repository}. */
    static Path localRepository(Path mavenHome) {
        Path standard = mavenHome.resolve("repository");
        Path settings = mavenHome.resolve("settings.xml");
        if (!Files.isRegularFile(settings)) {
            return standard;
        }
        try {
            String xml = Files.readString(settings);
            return PomConverter.children(xml, 0, xml.length()).stream().filter(e -> "settings".equals(e.name()))
                    .map(e -> PomConverter.childText(xml, e, "localRepository")).filter(Objects::nonNull)
                    .map(path -> path.replace("${user.home}", System.getProperty("user.home")))
                    .filter(PomConverter::literal).map(Path::of).findFirst().orElse(standard);
        } catch (IOException _) {
            return standard;
        }
    }

    // -------------------------------------------------------------------------
    // What the poms declare
    // -------------------------------------------------------------------------

    /** The elements at {@code path} below {@code <project>} and below each of its profiles. */
    private static Stream<Declared> declaredIn(String pom, String... path) {
        Stream<Declared> found = PomConverter.children(pom, 0, pom.length()).stream()
                .filter(e -> PROJECT.equals(e.name())).map(e -> new Declared(pom, e))
                .flatMap(project -> Stream.concat(Stream.of(project),
                        project.children("profiles").flatMap(profiles -> profiles.children("profile"))));
        for (String name : path) {
            found = found.flatMap(e -> e.children(name));
        }
        return found;
    }

    private Stream<Declared> declared(String... path) {
        return poms.stream().flatMap(pom -> declaredIn(pom, path));
    }

    private static Stream<Declared> runTimeDependencies(String pom) {
        return declaredIn(pom, DEPENDENCIES, DEPENDENCY).filter(d -> RUN_TIME_SCOPES.contains(scope(d)));
    }

    private static String scope(Declared dependency) {
        return Objects.requireNonNullElse(dependency.text("scope"), "compile");
    }

    /** The poms read, the project's first. */
    List<String> poms() {
        return poms;
    }

    /** The project's groupId, its own or the one it inherits. */
    Optional<String> groupId() {
        return poms.stream().map(pom -> PomConverter.topLevel(pom, GROUP_ID).map(e -> PomConverter.text(pom, e)))
                .flatMap(Optional::stream).findFirst()
                .or(() -> PomDependencies.parent(poms.getLast()).map(PomDependencies.Parent::groupId));
    }

    /** The coordinates of a parent that is neither on the disk nor in the local repository; empty when all were read. */
    Optional<String> unread() {
        return Optional.ofNullable(unread);
    }

    /** Whether the project is a parent or an aggregator, {@code <packaging>pom</packaging>}. */
    boolean pomPackaging() {
        return PomConverter.topLevel(poms.getFirst(), "packaging")
                .filter(e -> "pom".equals(PomConverter.text(poms.getFirst(), e))).isPresent();
    }

    /**
     * The module the project is a library of: one that depends on it in the same build, where the project declares
     * neither the plugin nor a main module itself.
     */
    Optional<String> libraryOf() {
        PomChain own = new PomChain(List.of(poms.getFirst()), null, null);
        return Optional.ofNullable(dependent).filter(_ -> !own.declaresPlugin() && own.mainModule().isEmpty());
    }

    /** Whether the project is one to start: not a parent, nor a library of another module. */
    boolean application() {
        return !pomPackaging() && libraryOf().isEmpty();
    }

    /** Whether the plugin is in a {@code <build><plugins>}: in {@code <pluginManagement>} alone, it runs nothing. */
    boolean declaresPlugin() {
        return declared(BUILD, PLUGINS, PLUGIN).anyMatch(p -> p.is(DevServiceWiring.PLUGIN));
    }

    private Stream<Declared> managedPlugin() {
        return declared(BUILD, "pluginManagement", PLUGINS, PLUGIN).filter(p -> p.is(DevServiceWiring.PLUGIN));
    }

    /** Whether a parent, or the project, gives the plugin its version once it is declared. */
    boolean managesPluginVersion() {
        return runtimeVersion().isPresent() || managedPlugin().anyMatch(p -> p.text(VERSION) != null);
    }

    /** Whether the plugin, once declared, is a build extension without saying it. */
    boolean managesPluginExtensions() {
        return runtimeVersion().isPresent() || managedPlugin().anyMatch(p -> "true".equals(p.text(EXTENSIONS)));
    }

    /** {@code vidocq.mainModule}, or the {@code <mainModule>} of the plugin's configuration, which wins. */
    Optional<String> mainModule() {
        return Stream.concat(
                Stream.concat(declared(BUILD, PLUGINS, PLUGIN).filter(p -> p.is(DevServiceWiring.PLUGIN)),
                                managedPlugin())
                        .flatMap(p -> p.children("configuration")).map(c -> c.text("mainModule")),
                declared("properties").map(p -> p.text(ApplicationDoctor.MAIN_MODULE)))
                .filter(Objects::nonNull).findFirst();
    }

    /** Whether {@code coordinate} is declared in a scope the application has when it runs. */
    boolean declaresAtRunTime(ExtensionCoordinate coordinate) {
        return poms.stream().flatMap(PomChain::runTimeDependencies).anyMatch(d -> d.is(coordinate));
    }

    /** The scope the project's own pom declares {@code coordinate} in; empty when it does not. */
    Optional<String> ownScope(ExtensionCoordinate coordinate) {
        return declaredIn(poms.getFirst(), DEPENDENCIES, DEPENDENCY).filter(d -> d.is(coordinate))
                .map(PomChain::scope).findFirst();
    }

    /** {@link PomDependencies#runtimeVersion} of the chain. */
    Optional<String> runtimeVersion() {
        return PomDependencies.runtimeVersion(poms.getLast());
    }

    /** {@link PomDependencies#versionsManaged} of the chain. */
    boolean versionsManaged() {
        return poms.stream().anyMatch(PomDependencies::versionsManaged);
    }

    /** {@link PomDependencies#codegenWiredByPlugin} of the chain. */
    boolean codegenWiredByPlugin() {
        return poms.stream().anyMatch(PomDependencies::codegenWiredByPlugin);
    }

    /** Whether the plugin is declared and wires the codegen bundles: a {@code <pluginManagement>} alone wires none. */
    boolean codegenWired() {
        return runtimeVersion().isPresent() ? codegenWiredByPlugin() : declaresPlugin() && codegenWiredByPlugin();
    }

    /**
     * The version to write on a {@code maven-compiler-plugin} the project does not declare yet, which Maven warns about
     * without one (BUG-20261205-25); {@code null} when a pom gives it, or a parent that could not be read may.
     */
    String compilerPluginVersion() {
        boolean given = unread != null || runtimeVersion().isPresent()
                || Stream.concat(declared(BUILD, PLUGINS, PLUGIN), declared(BUILD, "pluginManagement", PLUGINS, PLUGIN))
                        .anyMatch(p -> "maven-compiler-plugin".equals(p.text(ARTIFACT_ID)) && p.text(VERSION) != null);
        return given ? null : COMPILER_PLUGIN_VERSION;
    }

    /** {@link PomDependencies#processorPaths} of the chain. */
    List<ExtensionCoordinate> processorPaths() {
        return poms.stream().flatMap(pom -> PomDependencies.processorPaths(pom).stream()).toList();
    }

    /**
     * The Vidocq version the poms are on, as they write it ({@code 0.5.0}, {@code ${vidocq.version}}): the BOM's, else
     * the first version a Vidocq runtime dependency has.
     */
    Optional<String> vidocqVersion() {
        ExtensionCoordinate bom = new ExtensionCoordinate(RUNTIME_GROUP, PomConverter.BOM_ARTIFACT);
        List<Declared> dependencies = Stream.concat(declared("dependencyManagement", DEPENDENCIES, DEPENDENCY),
                declared(DEPENDENCIES, DEPENDENCY)).toList();
        return Stream.concat(dependencies.stream().filter(d -> d.is(bom)), dependencies.stream().filter(d ->
                        d.text(GROUP_ID) != null && (d.text(GROUP_ID) + ".").startsWith(RUNTIME_GROUP + ".")))
                .map(d -> d.text(VERSION)).filter(Objects::nonNull).findFirst();
    }
}
