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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
            "the dev console calls the repository methods by reflection (BUG-20261223-41)",
            "vidocq-runtime-integration-tests/vidocq-runtime-it-foy-websocket/src/main/java/module-info.java:"
                    + " io.vidocq.runtime.it.foywebsocket",
            "Foy creates a programmatic endpoint without a generated factory (BUG-20261223-40)");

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

    /** The {@code requires} of every application of this repository, by its descriptor under vidocq-runtime/. */
    private static Map<String, Set<String>> applicationRequires() {
        Path runtime = extensionsRoot().getParent();
        Map<String, Set<String>> byApplication = new TreeMap<>();
        for (Path root : List.of(runtime.resolve("vidocq-runtime-examples"),
                runtime.resolve("vidocq-runtime-integration-tests"))) {
            for (Path file : mainDescriptors(root, Integer.MAX_VALUE)) {
                Set<String> requires = new TreeSet<>();
                REQUIRES.matcher(read(file)).results().forEach(r -> requires.add(r.group(1)));
                byApplication.put(runtime.relativize(file).toString(), requires);
            }
        }
        assertTrue(byApplication.size() > 30, "the applications of this repository, found: " + byApplication.keySet());
        return byApplication;
    }

    @Test
    void anExtensionDoesNotAskTheApplicationForWhatItReExports() throws IOException {
        for (var entry : BROUGHT.entrySet()) {
            Path file = extensionsRoot().resolve(entry.getKey())
                    .resolve("src/main/resources/META-INF/vidocq/extension.properties");
            Properties properties = new Properties();
            try (var in = Files.newBufferedReader(file)) {
                properties.load(in);
            }
            Set<String> asked = new TreeSet<>();
            MODULE_NAME.matcher(properties.getProperty("module-info.requires", "")).results()
                    .forEach(module -> asked.add(module.group()));
            asked.retainAll(entry.getValue());
            assertEquals(Set.of(), asked, entry.getKey() + " asks the application for modules it re-exports");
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
