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
 * <p>The descriptors are read from the sources of this repository, as the architecture rules read its classes.</p>
 */
class ExtensionReExportsTest {

    private static final Pattern MODULE = Pattern.compile("^\\s*(?:open\\s+)?module\\s+([\\w.]+)\\s*\\{", Pattern.MULTILINE);
    private static final Pattern REQUIRES_TRANSITIVE =
            Pattern.compile("^\\s*requires\\s+transitive\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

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

    private static String moduleName(Path folder) {
        Matcher m = MODULE.matcher(read(folder.resolve("src/main/java/module-info.java")));
        assertTrue(m.find(), "no module declaration in " + folder);
        return m.group(1);
    }

    /** Module name → the modules it re-exports, for every extension of this repository. */
    private static Map<String, Set<String>> transitiveRequiresByModule() {
        Map<String, Set<String>> byModule = new HashMap<>();
        try (Stream<Path> walk = Files.walk(extensionsRoot(), 6)) {
            for (Path file : walk.filter(p -> p.endsWith("src/main/java/module-info.java")).toList()) {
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
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return byModule;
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
