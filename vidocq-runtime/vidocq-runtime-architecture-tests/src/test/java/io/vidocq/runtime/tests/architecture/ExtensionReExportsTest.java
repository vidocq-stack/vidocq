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
package io.vidocq.runtime.tests.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * An extension brings the API modules of its brick to the application with {@code requires transitive}, so that the
 * application names the extension alone (Vidocq/vidocq#1241): the descriptor of the extension re-exports them, and its
 * {@code extension.properties} no longer asks the application for a {@code module-info.requires} of them.
 *
 * <p>It never re-exports the container Vidocq starts: {@code io.vidocq.vauban.core} is an implementation detail of the
 * runtime, which an application does not read through its extensions (Vidocq/vidocq#1175). Vauban's public API,
 * {@code io.vidocq.vauban.api}, which the classes Vauban generates for the beans implement, reaches the application
 * through the runtime SPI: an application does not name it either.</p>
 *
 * <p>The descriptors are read from the sources of this repository, as the architecture rules read its classes.</p>
 */
class ExtensionReExportsTest {

    private static final Pattern MODULE = Pattern.compile("^\\s*(?:open\\s+)?module\\s+([\\w.]+)\\s*\\{", Pattern.MULTILINE);
    private static final Pattern REQUIRES_TRANSITIVE =
            Pattern.compile("^\\s*requires\\s+transitive\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern REQUIRES =
            Pattern.compile("^\\s*requires\\s+(?:(?:transitive|static)\\s+)*([\\w.]+)\\s*;", Pattern.MULTILINE);

    /** The Vidocq modules an application of each extension used to require, by the extension's folder. */
    private static final Map<String, Set<String>> BROUGHT = Map.ofEntries(
            entry("jakartaee-core/vidocq-runtime-cassini-rest-extension", "io.vidocq.cassini.api"),
            entry("jakartaee-web/vidocq-runtime-noether-persistence-extension", "io.vidocq.noether.jpa.core"),
            entry("jakartaee-core/vidocq-runtime-peano-el-extension", "io.vidocq.peano.api"),
            entry("jakartaee-web/vidocq-runtime-ibarra-pages-extension", "io.vidocq.ibarra.api", "io.vidocq.peano.api"),
            entry("jakartaee-web/vidocq-runtime-bodoni-jstl-extension", "io.vidocq.bodoni.core", "io.vidocq.ibarra.api",
                    "io.vidocq.peano.api"),
            entry("jakartaee-web/vidocq-runtime-mansart-pool-extension", "io.vidocq.mansart.pool.api"),
            entry("jakartaee-web/vidocq-runtime-mansart-data-extension", "io.vidocq.mansart.data.core", "jakarta.data"),
            entry("jakartaee-web/vidocq-runtime-mansart-transactions-extension", "jakarta.transaction"),
            entry("essentials/vidocq-runtime-chappe-webserver-extension", "io.vidocq.chappe.api",
                    "io.vidocq.chappe.websocket"),
            entry("jakartaee-web/vidocq-runtime-foy-servlet-extension", "io.vidocq.foy.api"),
            entry("jakartaee-web/vidocq-runtime-foy-websocket-extension", "io.vidocq.chappe.websocket"));

    /** The group folder of the extension (essentials, jakartaee-core or jakartaee-web) and its folder. */
    private static Map.Entry<String, Set<String>> entry(String folder, String... modules) {
        return Map.entry("vidocq-runtime-extensions-" + folder, Set.of(modules));
    }

    private static final Pattern MODULE_NAME = Pattern.compile("[^,\\s]+");

    /** The prefix of the Jakarta API modules. */
    private static final String JAKARTA = "jakarta.";

    /** What separates the entries of a class or module path. */
    private static final Pattern PATH_SEPARATOR = Pattern.compile(Pattern.quote(File.pathSeparator));

    /** The module of the container: an extension may require it, never re-export it. */
    private static final String CONTAINER = "io.vidocq.vauban.core";

    /** Vauban's public API, which the runtime SPI re-exports. */
    private static final String VAUBAN_API = "io.vidocq.vauban.api";

    /**
     * The {@code opens} an application of this repository still declares, each with its reason: none is for the
     * classes Vidocq reaches, which it reaches through code generated at build (Vidocq/vidocq#1241).
     */
    private static final Map<String, String> OPENS_KEPT = Map.of(
            "vidocq-runtime-examples/vidocq-runtime-mansart-h2-example/src/main/java/module-info.java: db.migration",
            "VDSMLT reads its scripts as resources, which a named module encapsulates",
            "vidocq-runtime-examples/vidocq-runtime-mansart-h2-example/src/main/java/module-info.java:"
                    + " io.vidocq.runtime.examples.mansart",
            "the module-path dev launch reaches Cassini's and Vauban's reflective tiers (BUG-20261223-42)");

    private static final Pattern OPENS = Pattern.compile("^\\s*opens\\s+([\\w.]+)", Pattern.MULTILINE);

    @Test
    void anExtensionReExportsTheModulesItsApplicationNoLongerRequires() {
        Map<String, Set<String>> reExports = transitiveRequiresByModule();
        for (var entry : BROUGHT.entrySet()) {
            Path folder = extensionsRoot().resolve(entry.getKey());
            Set<String> reached = closure(moduleName(folder), reExports);
            assertTrue(reached.containsAll(entry.getValue()),
                    entry.getKey() + " must re-export " + entry.getValue() + " with requires transitive, reaches "
                            + reached);
        }
    }

    @Test
    void noExtensionReExportsTheContainer() {
        Map<String, Set<String>> reExports = transitiveRequiresByModule(repositoryRoot(), Integer.MAX_VALUE);
        Set<String> extensions = transitiveRequiresByModule(extensionsRoot(), 6).keySet();
        assertTrue(extensions.size() > 20, "the extensions of this repository, found: " + extensions);
        Set<String> leaking = new TreeSet<>();
        for (String extension : extensions) {
            if (closure(extension, reExports).contains(CONTAINER)) {
                leaking.add(extension);
            }
        }
        assertEquals(Set.of(), leaking, "these extensions make their application read " + CONTAINER
                + " through a requires transitive");
    }

    /**
     * The applications of this repository, its examples and the modules of its integration tests, fixtures included:
     * none names {@code io.vidocq.vauban.api} when another of its {@code requires} gives it already.
     */
    @Test
    void anApplicationDoesNotRequireTheVaubanApiItsExtensionsGive() {
        Map<String, Set<String>> reExports = transitiveRequiresByModule(repositoryRoot(), Integer.MAX_VALUE);
        Set<String> redundant = new TreeSet<>();
        applicationRequires().forEach((application, requires) -> {
            Set<String> others = new TreeSet<>(requires);
            if (others.remove(VAUBAN_API)
                    && others.stream().anyMatch(m -> closure(m, reExports).contains(VAUBAN_API))) {
                redundant.add(application);
            }
        });
        assertEquals(Set.of(), redundant, "these applications require " + VAUBAN_API + ", which their other requires"
                + " give: drop the line");
    }

    /**
     * No application reads the container, neither with a {@code requires} of its own nor through another module: the
     * classes Vauban generates for its beans, intercepted ones included, name Vauban's API alone (Vidocq/vidocq#1175).
     */
    @Test
    void anApplicationDoesNotReadTheContainer() {
        Map<String, Set<String>> reExports = transitiveRequiresByModule(repositoryRoot(), Integer.MAX_VALUE);
        Set<String> reading = new TreeSet<>();
        applicationRequires().forEach((application, requires) -> {
            if (requires.contains(CONTAINER)
                    || requires.stream().anyMatch(m -> closure(m, reExports).contains(CONTAINER))) {
                reading.add(application);
            }
        });
        assertEquals(Set.of(), reading, "these applications read " + CONTAINER);
    }

    /**
     * No application of this repository, examples and integration tests with their fixtures, opens a package for
     * Vidocq: an {@code opens} it keeps is listed in {@link #OPENS_KEPT} with the reason, a bug or a resource folder.
     */
    @Test
    void anApplicationOpensNoPackageForVidocq() {
        Path runtime = extensionsRoot().getParent();
        Set<String> opened = new TreeSet<>();
        for (Path root : List.of(runtime.resolve("vidocq-runtime-examples"),
                runtime.resolve("vidocq-runtime-integration-tests"))) {
            for (Path file : mainDescriptors(root, Integer.MAX_VALUE)) {
                OPENS.matcher(withoutComments(read(file))).results()
                        .forEach(o -> opened.add(runtime.relativize(file) + ": " + o.group(1)));
            }
        }
        assertEquals(new TreeSet<>(OPENS_KEPT.keySet()), opened, "an application opens a package for Vidocq: remove"
                + " the opens, or fix what reflects on it and list it here with the bug until then");
    }

    /** {@code source} without its comments, so that an {@code opens} a comment quotes is not one. */
    private static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }

    /**
     * The {@code requires} of every application of this repository, by its descriptor under vidocq-runtime/: the
     * examples, the integration tests and their fixtures, and the projects the Maven plugin's invoker tests build.
     */
    private static Map<String, Set<String>> applicationRequires() {
        Path runtime = extensionsRoot().getParent();
        Map<String, Set<String>> byApplication = new TreeMap<>();
        for (Path root : List.of(runtime.resolve("vidocq-runtime-examples"),
                runtime.resolve("vidocq-runtime-integration-tests"),
                runtime.resolve("vidocq-runtime-maven-plugin/src/it"))) {
            for (Path file : mainDescriptors(root, Integer.MAX_VALUE)) {
                Set<String> requires = new TreeSet<>();
                REQUIRES.matcher(withoutComments(read(file))).results().forEach(r -> requires.add(r.group(1)));
                byApplication.put(runtime.relativize(file).toString(), requires);
            }
        }
        assertTrue(byApplication.size() > 30, "the applications of this repository, found: " + byApplication.keySet());
        return byApplication;
    }

    /**
     * The applications of this repository, its examples and the modules of its integration tests, fixtures included:
     * none names a Jakarta API another of its {@code requires} gives already, an extension most often. Cassini gives
     * CDI, Inject, REST and JSON-B, the data extension Jakarta Data and Persistence, the transactions extension Jakarta
     * Transactions (Vidocq/vidocq#1241). The API jars count: {@code jakarta.cdi} re-exports {@code jakarta.inject}.
     */
    @Test
    void anApplicationDoesNotRequireAJakartaApiItsOtherRequiresGive() {
        Map<String, Set<String>> reExports = allReExports();
        Set<String> redundant = new TreeSet<>();
        applicationRequires().forEach((application, requires) -> {
            for (String module : requires) {
                if (module.startsWith(JAKARTA) && requires.stream().filter(other -> !other.equals(module))
                        .anyMatch(other -> closure(other, reExports).contains(module))) {
                    redundant.add(application + ": " + module);
                }
            }
        });
        assertEquals(Set.of(), redundant, "these applications require a Jakarta API their other requires give: drop"
                + " the line");
    }

    /** The rule above reads what the API jars re-export, or it would miss {@code jakarta.cdi}'s Inject. */
    @Test
    void theApiJarsOfTheClassPathAreRead() {
        Map<String, Set<String>> apis = apiReExports();
        assertTrue(apis.getOrDefault("jakarta.cdi", Set.of()).contains("jakarta.inject"),
                "jakarta.cdi re-exports jakarta.inject, read: " + apis.get("jakarta.cdi"));
    }

    /**
     * No extension asks its application, in {@code module-info.requires}, for a module it re-exports: the tooling writes
     * the line into every application of the extension, and the line is redundant there (Vidocq/vidocq#1241).
     */
    @Test
    void anExtensionDoesNotAskTheApplicationForWhatItReExports() throws IOException {
        Map<String, Set<String>> reExports = allReExports();
        Map<String, Set<String>> asking = new TreeMap<>();
        for (Path file : descriptors()) {
            Properties properties = new Properties();
            try (var in = Files.newBufferedReader(file)) {
                properties.load(in);
            }
            Set<String> asked = new TreeSet<>();
            MODULE_NAME.matcher(properties.getProperty("module-info.requires", "")).results()
                    .forEach(module -> asked.add(module.group()));
            // <group>/<extension>/src/main/resources/META-INF/vidocq/extension.properties
            Path folder = extensionsRoot().resolve(extensionsRoot().relativize(file).subpath(0, 2));
            asked.retainAll(closure(moduleName(folder), reExports));
            if (!asked.isEmpty()) {
                asking.put(extensionsRoot().relativize(folder).toString(), asked);
            }
        }
        assertEquals(Map.of(), asking, "these extensions ask the application for modules they re-export");
    }

    /** The descriptor of every extension of this repository. */
    private static List<Path> descriptors() {
        try (Stream<Path> walk = Files.walk(extensionsRoot(), 8)) {
            List<Path> found = walk.filter(p -> p.endsWith("src/main/resources/META-INF/vidocq/extension.properties"))
                    .filter(p -> !extensionsRoot().relativize(p).toString().contains("target")).sorted().toList();
            assertTrue(found.size() > 20, "the extension descriptors of this repository, found: " + found);
            return found;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What every module re-exports: the modules of this repository, from their sources, and the API jars. */
    private static Map<String, Set<String>> allReExports() {
        Map<String, Set<String>> all = new HashMap<>(apiReExports());
        transitiveRequiresByModule(repositoryRoot(), Integer.MAX_VALUE)
                .forEach((module, transitive) -> all.merge(module, transitive, (a, b) -> {
                    Set<String> union = new HashSet<>(a);
                    union.addAll(b);
                    return union;
                }));
        return all;
    }

    /**
     * Module name → the modules it re-exports, for the named {@code jakarta.*} modules of this test's class and module
     * paths: the API jars, whose module descriptor is compiled, the extensions bring.
     */
    private static Map<String, Set<String>> apiReExports() {
        Map<String, Set<String>> byModule = new HashMap<>();
        for (String property : List.of("java.class.path", "jdk.module.path")) {
            for (String entry : PATH_SEPARATOR.splitAsStream(System.getProperty(property, "")).toList()) {
                if (entry.endsWith(".jar")) {
                    descriptor(Path.of(entry)).filter(d -> d.name().startsWith(JAKARTA))
                            .ifPresent(d -> byModule.put(d.name(), d.requires().stream()
                                    .filter(r -> r.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE))
                                    .map(ModuleDescriptor.Requires::name)
                                    .collect(Collectors.toSet())));
                }
            }
        }
        return byModule;
    }

    /** The compiled descriptor of {@code jar}, none for an automatic module or a jar the finder refuses. */
    private static Optional<ModuleDescriptor> descriptor(Path jar) {
        try {
            return ModuleFinder.of(jar).findAll().stream().map(ModuleReference::descriptor)
                    .filter(d -> !d.isAutomatic()).findFirst();
        } catch (FindException _) {
            return Optional.empty();
        }
    }

    private static Path extensionsRoot() {
        return Path.of("").toAbsolutePath().getParent().resolve("vidocq-runtime-extensions");
    }

    /** The root of the monorepo: this module sits in {@code vidocq-runtime/}. */
    private static Path repositoryRoot() {
        return Path.of("").toAbsolutePath().getParent().getParent();
    }

    private static String moduleName(Path folder) {
        Matcher m = MODULE.matcher(read(folder.resolve("src/main/java/module-info.java")));
        assertTrue(m.find(), "no module declaration in " + folder);
        return m.group(1);
    }

    /** Module name → the modules it re-exports, for every extension of this repository. */
    private static Map<String, Set<String>> transitiveRequiresByModule() {
        return transitiveRequiresByModule(extensionsRoot(), 6);
    }

    /** Module name → the modules it re-exports, for every main descriptor under {@code root}, build outputs aside. */
    private static Map<String, Set<String>> transitiveRequiresByModule(Path root, int depth) {
        Map<String, Set<String>> byModule = new HashMap<>();
        for (Path file : mainDescriptors(root, depth)) {
            String source = read(file);
            Matcher name = MODULE.matcher(source);
            if (!name.find()) {
                continue;
            }
            Set<String> transitive = new HashSet<>();
            Matcher requires = REQUIRES_TRANSITIVE.matcher(source);
            while (requires.find()) {
                transitive.add(requires.group(1));
            }
            byModule.put(name.group(1), transitive);
        }
        return byModule;
    }

    /** The main descriptors under {@code root}, build outputs aside. */
    private static List<Path> mainDescriptors(Path root, int depth) {
        try (Stream<Path> walk = Files.walk(root, depth)) {
            return walk.filter(p -> p.endsWith("src/main/java/module-info.java"))
                    .filter(p -> !root.relativize(p).toString().contains("target")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What a module that requires {@code module} reads through it: its {@code requires transitive}, followed. */
    private static Set<String> closure(String module, Map<String, Set<String>> reExports) {
        Set<String> reached = new TreeSet<>();
        Deque<String> pending = new ArrayDeque<>(List.of(module));
        while (!pending.isEmpty()) {
            for (String next : reExports.getOrDefault(pending.pop(), Set.of())) {
                if (reached.add(next)) {
                    pending.push(next);
                }
            }
        }
        return reached;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
