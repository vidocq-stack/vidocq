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
package io.vidocq.runtime.maven;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Puts on maven-compiler-plugin's {@code annotationProcessorPaths}, in the effective model, the Vauban indexer
 * ({@code vidocq-runtime-core-codegen}) and the codegen bundle of each catalog extension the project depends on
 * outside the test scope (Vidocq/vidocq#339, evolution 2), and of each one such an extension brings, which the
 * application uses without declaring it (BUG-20261204-72). A path the project already declares is kept as it is.
 *
 * <p>The paths go into the plugin's configuration and into each of its executions, as Maven has already copied the
 * plugin's configuration into them when it built the model. Only a project that declares this plugin is touched:
 * in a multi-module build, the other modules are libraries.</p>
 *
 * <p>Compiled for Java 17, with {@link CodegenPathsParticipant}, and reading the extension catalog as a resource
 * rather than through {@code vidocq-runtime-tooling} (Java 25): an IDE may run its Maven import on an older runtime,
 * as VS Code's Java extension does on Java 21, and a participant it cannot load fails the whole import.</p>
 */
final class CodegenPaths {

    static final String RUNTIME_GROUP = "io.vidocq.runtime";
    static final String CORE = "vidocq-runtime-core";
    static final String CORE_CODEGEN = "vidocq-runtime-core-codegen";
    private static final String PLUGIN = "vidocq-runtime-maven-plugin";
    private static final String COMPILER = "org.apache.maven.plugins:maven-compiler-plugin";
    private static final String PATHS = "annotationProcessorPaths";
    /** Generated from the extensions' descriptors; read by {@code KnownExtensions} too. */
    static final String CATALOG = "META-INF/vidocq/extension-catalog.properties";
    private static final String ARTIFACT_ID = ".artifactId";
    private static final Properties EXTENSIONS = catalog();
    /** {@code groupId:artifactId} of a catalog extension → its id. */
    private static final Map<String, String> IDS = ids();

    private CodegenPaths() {}

    /** Wires the paths {@code model} lacks and returns their artifactIds, in the order added. */
    static List<String> wire(Model model) {
        if (!declaresThePlugin(model)) {
            return List.of();
        }
        Plugin compiler = model.getBuild().getPluginsAsMap().get(COMPILER);
        Map<String, String[]> wanted = wanted(model);
        if (compiler == null || wanted.isEmpty()) {
            return List.of();
        }
        List<String> added = new ArrayList<>();
        addTo(compiler.getConfiguration(), compiler::setConfiguration, wanted, added);
        for (PluginExecution execution : compiler.getExecutions()) {
            addTo(execution.getConfiguration(), execution::setConfiguration, wanted, added);
        }
        return added;
    }

    /** Whether the build of {@code model} holds this plugin, as a build extension or not. */
    static boolean declaresThePlugin(Model model) {
        return model.getBuild() != null && model.getBuild().getPlugins().stream()
                .anyMatch(p -> RUNTIME_GROUP.equals(p.getGroupId()) && PLUGIN.equals(p.getArtifactId()));
    }

    /**
     * artifactId → {groupId, artifactId, version}: the indexer first, then one bundle per extension, then those of the
     * extensions they bring. A bundle takes the version of its extension when the project declares it, else of the one
     * that brings it.
     */
    private static Map<String, String[]> wanted(Model model) {
        Map<String, String[]> wanted = new LinkedHashMap<>();
        Map<String, String[]> brought = new LinkedHashMap<>();
        String runtimeVersion = null;
        for (Dependency d : model.getDependencies()) {
            if ("test".equals(d.getScope())) {
                continue;
            }
            if (RUNTIME_GROUP.equals(d.getGroupId()) && CORE.equals(d.getArtifactId())) {
                runtimeVersion = d.getVersion();
            }
            String id = IDS.get(d.getGroupId() + ":" + d.getArtifactId());
            if (id != null) {
                addBundle(id, d.getVersion(), wanted);
                addBrought(id, d.getVersion(), brought, new HashSet<>());
            }
            if (runtimeVersion == null && !(wanted.isEmpty() && brought.isEmpty())) {
                runtimeVersion = d.getVersion();
            }
        }
        if (runtimeVersion == null) {
            return Map.of();
        }
        Map<String, String[]> ordered = new LinkedHashMap<>();
        ordered.put(CORE_CODEGEN, new String[] {RUNTIME_GROUP, CORE_CODEGEN, runtimeVersion});
        ordered.putAll(wanted);
        brought.forEach(ordered::putIfAbsent);
        return ordered;
    }

    /** Adds the bundle of the extension {@code id} to {@code bundles}, when it ships one. */
    private static void addBundle(String id, String version, Map<String, String[]> bundles) {
        String codegen = property(id, ".codegen");
        if (!codegen.isEmpty()) {
            bundles.putIfAbsent(codegen, new String[] {property(id, ".groupId"), codegen, version});
        }
    }

    /** Adds the bundles of the extensions {@code id} brings, transitively; {@code seen} ends a cycle. */
    private static void addBrought(String id, String version, Map<String, String[]> bundles, Set<String> seen) {
        for (String brought : property(id, ".brings-extensions").split(",", -1)) {
            String other = brought.strip();
            if (!other.isEmpty() && seen.add(other)) {
                addBundle(other, version, bundles);
                addBrought(other, version, bundles, seen);
            }
        }
    }

    private static void addTo(Object configuration, Consumer<Object> setter, Map<String, String[]> wanted,
                              List<String> added) {
        Xpp3Dom config = (Xpp3Dom) configuration;
        if (config == null) {
            config = new Xpp3Dom("configuration");
            setter.accept(config);
        }
        Xpp3Dom paths = config.getChild(PATHS);
        if (paths == null) {
            paths = new Xpp3Dom(PATHS);
            config.addChild(paths);
        }
        List<String> declared = new ArrayList<>();
        for (Xpp3Dom path : paths.getChildren("path")) {
            Xpp3Dom artifactId = path.getChild("artifactId");
            if (artifactId != null && artifactId.getValue() != null) {
                declared.add(artifactId.getValue().strip());
            }
        }
        for (String[] coordinate : wanted.values()) {
            if (declared.contains(coordinate[1])) {
                continue;
            }
            Xpp3Dom path = new Xpp3Dom("path");
            path.addChild(element("groupId", coordinate[0]));
            path.addChild(element("artifactId", coordinate[1]));
            path.addChild(element("version", coordinate[2]));
            paths.addChild(path);
            if (!added.contains(coordinate[1])) {
                added.add(coordinate[1]);
            }
        }
    }

    private static Properties catalog() {
        Properties catalog = new Properties();
        try (InputStream in = CodegenPaths.class.getClassLoader().getResourceAsStream(CATALOG)) {
            if (in == null) {
                throw new IllegalStateException(CATALOG + " is missing from the plugin's class path");
            }
            catalog.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return catalog;
    }

    private static Map<String, String> ids() {
        Map<String, String> ids = new HashMap<>();
        for (String key : EXTENSIONS.stringPropertyNames()) {
            if (key.endsWith(ARTIFACT_ID)) {
                String id = key.substring(0, key.length() - ARTIFACT_ID.length());
                ids.put(property(id, ".groupId") + ":" + property(id, ARTIFACT_ID), id);
            }
        }
        return ids;
    }

    /** The {@code key} of the extension {@code id} in the catalog, empty when its descriptor has none. */
    private static String property(String id, String key) {
        return EXTENSIONS.getProperty(id + key, "").strip();
    }

    private static Xpp3Dom element(String name, String value) {
        Xpp3Dom element = new Xpp3Dom(name);
        element.setValue(value);
        return element;
    }
}
