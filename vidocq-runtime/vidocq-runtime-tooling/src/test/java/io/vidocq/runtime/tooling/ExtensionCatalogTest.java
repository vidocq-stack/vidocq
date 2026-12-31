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

import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CLI's extension catalog comes from the extensions themselves (vidocq#314): each one ships
 * {@value KnownExtensions#DESCRIPTOR}, and this test rebuilds {@value KnownExtensions#CATALOG_RESOURCE} from the
 * reactor's sources, so the committed catalog cannot drift from them.
 */
class ExtensionCatalogTest {

    private static final Path EXTENSIONS = Path.of("..", "vidocq-runtime-extensions");
    private static final Path COMMITTED = Path.of("src", "main", "resources", KnownExtensions.CATALOG_RESOURCE);
    private static final String REGENERATE =
            "./mvnw -pl vidocq-runtime-tooling test -Dtest=ExtensionCatalogTest -Dvidocq.catalog.write=true";
    private static final String GROUP_ID = "project/groupId";
    private static final String ARTIFACT_ID = "project/artifactId";
    private static final String PARENT_GROUP_ID = "project/parent/groupId";
    private static final Pattern MODULE = Pattern.compile("\\bmodule\\s+([\\w.]+)\\s*\\{");

    @Test
    void theCommittedCatalogIsTheOneTheExtensionsDescribe() throws IOException {
        String expected = render(EXTENSIONS);
        if (Boolean.getBoolean("vidocq.catalog.write")) {
            Files.createDirectories(COMMITTED.getParent());
            Files.writeString(COMMITTED, expected);
        }

        assertTrue(Files.isRegularFile(COMMITTED), COMMITTED + " is missing; generate it with " + REGENERATE);
        assertEquals(expected, Files.readString(COMMITTED),
                "an extension descriptor changed; regenerate the catalog with " + REGENERATE);
    }

    @Test
    void everyCodegenBundleIsAModuleOfTheReactor() throws IOException {
        Properties catalog = new Properties();
        catalog.load(new StringReader(render(EXTENSIONS)));
        for (String key : catalog.stringPropertyNames()) {
            if (key.endsWith(".codegen")) {
                String bundle = catalog.getProperty(key);
                assertTrue(ReactorExtensions.projects(EXTENSIONS).stream()
                                .anyMatch(p -> p.getFileName().toString().equals(bundle)),
                        key + " names " + bundle + ", which is no project of " + EXTENSIONS);
            }
        }
    }

    /**
     * The extensions another one depends on for its own work only, though they have a bundle: what the application
     * writes for them needs the application to declare them.
     */
    private static final Map<String, Set<String>> INTERNAL = Map.of(
            // Their endpoints are theirs. A resource of the application needs `requires` the two do not write.
            "health-knock", Set.of("rest-cassini"),
            "metrics-dirac", Set.of("rest-cassini"),
            // The expressions of the annotations. The accessors of a @Named bean need `requires io.vidocq.jakartaee.peano.api`.
            "security-kerckhoffs", Set.of("el-peano"));

    /**
     * Vidocq/vidocq#925: {@code requires-extensions} names extensions, or capabilities some extension implements, which
     * the tooling meets with the default implementation when the project has none: anything else is a typo.
     */
    @Test
    void everyRequiredNameIsAnExtensionOrACapabilityWithADefault() {
        for (RegistryEntry e : KnownExtensions.catalog()) {
            for (String required : KnownExtensions.requiredExtensions(e.id())) {
                boolean extension = KnownExtensions.byId(required).isPresent();
                boolean capability = KnownExtensions.isCapability(required)
                        && KnownExtensions.defaultImplementation(required).isPresent();
                assertTrue(extension || capability, e.id() + " requires " + required
                        + ", which is no extension of the catalog, nor a capability with a default implementation");
            }
        }
    }

    /**
     * BUG-20261204-72, -76: an extension whose pom depends on one with a codegen bundle says whether the application uses
     * it too, with {@code brings-extensions}: the plugin then wires that bundle. Nothing else would, as the application
     * need not declare what comes along.
     */
    @Test
    void anExtensionWithABundleComesAlongWithIt() throws IOException {
        Map<String, String> bundled = new TreeMap<>();
        for (RegistryEntry e : KnownExtensions.catalog()) {
            if (KnownExtensions.codegenBundle(e.id()).isPresent()) {
                bundled.put(e.artifactId(), e.id());
            }
        }
        for (RegistryEntry e : KnownExtensions.catalog()) {
            Set<String> silent = new TreeSet<>();
            for (Map.Entry<String, String> dependency : texts(pomOf(e.artifactId()),
                    at -> at.equals("project/dependencies/dependency/artifactId"))) {
                if (bundled.containsKey(dependency.getValue())) {
                    silent.add(bundled.get(dependency.getValue()));
                }
            }
            silent.removeAll(KnownExtensions.brought(List.of(e.id())));
            silent.removeAll(INTERNAL.getOrDefault(e.id(), Set.of()));
            assertEquals(Set.of(), silent, e.id() + " depends on these extensions, which have a codegen bundle: name them"
                    + " in brings-extensions of its " + KnownExtensions.DESCRIPTOR + ", or in INTERNAL with the reason");
        }
    }

    private static Path pomOf(String artifactId) throws IOException {
        return ReactorExtensions.project(EXTENSIONS, artifactId).resolve("pom.xml");
    }

    /** Vidocq/vidocq#353: the CLI lists the catalog by family, so no extension may leave it out. */
    @Test
    void everyExtensionNamesItsFamily() throws IOException {
        Properties catalog = new Properties();
        catalog.load(new StringReader(render(EXTENSIONS)));
        for (String key : catalog.stringPropertyNames()) {
            if (key.endsWith(".artifactId")) {
                String id = key.substring(0, key.length() - ".artifactId".length());
                String family = catalog.getProperty(id + ".family");
                assertNotNull(family, id + " names no family in its " + KnownExtensions.DESCRIPTOR);
                ExtensionFamily.of(family);
            }
        }
    }

    /**
     * The catalog the reactor's extension descriptors describe: per extension id, its Maven coordinates and
     * Java module, read from its pom and {@code module-info.java}, then the descriptor's own keys, sorted.
     */
    static String render(Path extensions) throws IOException {
        Map<String, Map<String, String>> entries = new TreeMap<>();
        Path source = Path.of("src", "main", "resources", KnownExtensions.DESCRIPTOR);
        List<Path> projects = ReactorExtensions.projects(extensions);
        try (var descriptors = Files.walk(extensions, 8)) {
            for (Path descriptor : descriptors.filter(p -> p.endsWith(source)).sorted().toList()) {
                Path module = descriptor;
                for (int i = 0; i < source.getNameCount(); i++) {
                    module = module.getParent();
                }
                if (!projects.contains(module)) {
                    continue;
                }
                Properties props = new Properties();
                try (InputStream in = Files.newInputStream(descriptor)) {
                    props.load(in);
                }
                String id = props.getProperty("id");
                assertNotNull(id, descriptor + " declares no id");
                Map<String, String> entry = new TreeMap<>();
                Map<String, String> pom = topLevel(module.resolve("pom.xml"));
                entry.put("groupId", pom.getOrDefault(GROUP_ID, pom.get(PARENT_GROUP_ID)));
                entry.put("artifactId", pom.get(ARTIFACT_ID));
                entry.put("module", moduleName(module.resolve("src/main/java/module-info.java")));
                props.stringPropertyNames().stream().filter(k -> !k.equals("id"))
                        .forEach(k -> entry.put(k, props.getProperty(k).strip()));
                assertNull(entries.put(id, entry), "two extensions declare the id " + id);
            }
        }
        StringBuilder out = new StringBuilder()
                .append("# Generated from each extension's ").append(KnownExtensions.DESCRIPTOR)
                .append(" by ExtensionCatalogTest: do not edit.\n")
                .append("# Regenerate: ").append(REGENERATE).append('\n');
        // Coordinates and module first, then the descriptor's keys in order.
        entries.forEach((id, entry) -> {
            out.append('\n');
            for (String key : new String[] {"groupId", "artifactId", "module"}) {
                out.append(id).append('.').append(key).append(" = ").append(entry.remove(key)).append('\n');
            }
            entry.forEach((key, value) -> out.append(id).append('.').append(key).append(" = ").append(value)
                    .append('\n'));
        });
        return out.toString();
    }

    /** The project's groupId, its parent's and its artifactId, keyed by their path in the pom. */
    private static Map<String, String> topLevel(Path pom) throws IOException {
        Map<String, String> found = new TreeMap<>();
        for (Map.Entry<String, String> element : texts(pom,
                at -> at.equals(GROUP_ID) || at.equals(ARTIFACT_ID) || at.equals(PARENT_GROUP_ID))) {
            found.put(element.getKey(), element.getValue());
        }
        return found;
    }

    /** The text of each element of {@code pom} whose path, such as {@code project/artifactId}, {@code wanted} accepts. */
    static List<Map.Entry<String, String>> texts(Path pom, Predicate<String> wanted) throws IOException {
        List<Map.Entry<String, String>> found = new ArrayList<>();
        try (InputStream in = Files.newInputStream(pom)) {
            XMLStreamReader xml = XMLInputFactory.newFactory().createXMLStreamReader(in);
            Deque<String> path = new ArrayDeque<>();
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    path.addLast(xml.getLocalName());
                    String at = String.join("/", path);
                    if (wanted.test(at)) {
                        // getElementText consumes the end tag.
                        found.add(Map.entry(at, xml.getElementText().strip()));
                        path.removeLast();
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    path.removeLast();
                }
            }
        } catch (XMLStreamException e) {
            throw new IOException("cannot read " + pom, e);
        }
        return found;
    }

    private static String moduleName(Path moduleInfo) throws IOException {
        String source = Files.readString(moduleInfo).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
        Matcher m = MODULE.matcher(source);
        assertTrue(m.find(), moduleInfo + " declares no module");
        return m.group(1);
    }
}
