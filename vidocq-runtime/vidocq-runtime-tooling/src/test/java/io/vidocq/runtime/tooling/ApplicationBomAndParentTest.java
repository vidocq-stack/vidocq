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
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#339: an application takes its parent and its versions from {@code vidocq-runtime-parent} and
 * {@code vidocq-runtime-bom}, not from the reactor's own root, which carries the CI, SonarQube and TCK settings of
 * this repository.
 */
class ApplicationBomAndParentTest {

    private static final Path ROOT = Path.of("..");
    private static final String RUNTIME_GROUP = "io.vidocq.runtime";

    /** The folders of the monorepo that hold the bricks, one level each: stable, then preview. */
    private static final List<Path> BRICK_LEVELS = List.of(
            ROOT.resolve("../vidocq-components"), ROOT.resolve("../vidocq-preview"));

    /** Published modules an application never declares as a dependency. */
    private static final Set<String> NOT_A_DEPENDENCY = Set.of(
            "vidocq-runtime-bom", "vidocq-runtime-parent", "vidocq-runtime-maven-plugin");

    /** Published, but built in a profile only: they need a JDK the default build does not use (crac: jdk.crac). */
    private static final Set<String> PROFILE_ONLY = Set.of(
            "io.vidocq.runtime.extensions.essentials:vidocq-runtime-crac-extension");

    @Test
    void theReactorRootIsTheBuildOfThisRepositoryNotTheApplicationParent() throws Exception {
        Element root = pom(ROOT).getDocumentElement();

        assertEquals("vidocq-runtime-build", child(root, "artifactId"));
        assertTrue(modules(ROOT).containsAll(List.of("vidocq-runtime-bom", "vidocq-runtime-parent")),
                "the reactor builds and publishes the BOM and the application parent");
    }

    @Test
    void theBomManagesEveryPublishedArtifactAtTheReactorVersion() throws Exception {
        String version = reactorVersion();
        Map<String, String> managed = managedVersions(pom(ROOT.resolve("vidocq-runtime-bom")));

        Set<String> missing = new TreeSet<>();
        for (String artifact : publishedArtifacts()) {
            if (!NOT_A_DEPENDENCY.contains(artifact.substring(artifact.indexOf(':') + 1))
                    && !version.equals(managed.get(artifact))) {
                missing.add(artifact);
            }
        }
        assertTrue(missing.isEmpty(), "published artifacts the BOM does not manage at " + version + ": " + missing);
    }

    /**
     * The monorepo publishes the bricks with the runtime, at one version: an application that declares a brick module
     * (vauban-junit, cassini-client, ...) takes its version from the BOM too.
     */
    @Test
    void theBomManagesEveryPublishedBrickModuleAtTheReactorVersion() throws Exception {
        String version = reactorVersion();
        Map<String, String> managed = managedVersions(pom(ROOT.resolve("vidocq-runtime-bom")));
        Set<String> bricks = publishedBrickArtifacts();

        Set<String> missing = new TreeSet<>();
        for (String artifact : bricks) {
            if (!version.equals(managed.get(artifact))) {
                missing.add(artifact);
            }
        }
        assertFalse(bricks.isEmpty(), "no brick found next to the runtime");
        assertTrue(missing.isEmpty(), "published brick modules the BOM does not manage at " + version + ": " + missing);
    }

    @Test
    void theBomManagesNothingButThePublishedArtifacts() throws Exception {
        Set<String> published = publishedArtifacts();
        published.addAll(publishedBrickArtifacts());
        Set<String> foreign = new TreeSet<>(managedVersions(pom(ROOT.resolve("vidocq-runtime-bom"))).keySet());
        foreign.removeAll(published);

        assertTrue(foreign.isEmpty(), "the BOM manages artifacts this reactor does not publish: " + foreign);
    }

    @Test
    void theApplicationParentImportsTheBomAndWiresTheBuildOfAnApplication() throws Exception {
        String version = reactorVersion();
        Path dir = ROOT.resolve("vidocq-runtime-parent");
        Element project = pom(dir).getDocumentElement();
        String text = Files.readString(dir.resolve("pom.xml"));

        Element bom = elements(project, "dependencyManagement", "dependencies", "dependency").stream()
                .filter(d -> "vidocq-runtime-bom".equals(child(d, "artifactId")))
                .findFirst().orElseThrow(() -> new AssertionError("the parent does not import the BOM"));
        assertEquals("import", child(bom, "scope"));
        assertEquals("pom", child(bom, "type"));
        assertEquals(version, child(bom, "version"));

        Element plugin = elements(project, "build", "pluginManagement", "plugins", "plugin").stream()
                .filter(p -> "vidocq-runtime-maven-plugin".equals(child(p, "artifactId")))
                .findFirst().orElseThrow(() -> new AssertionError("the parent does not manage the Vidocq plugin"));
        assertEquals(version, child(plugin, "version"));
        // The plugin wires each extension's codegen bundle: an extension is a dependency, nothing more (#339).
        assertEquals("true", child(plugin, "extensions"), "the Vidocq plugin is not loaded as a build extension");
        for (String goal : List.of("checkpom", "check-module-info", "module-provides", "package")) {
            assertTrue(text.contains("<goal>" + goal + "</goal>"), "the Vidocq plugin does not run " + goal);
        }
        assertTrue(text.contains("<artifactId>vidocq-runtime-core-codegen</artifactId>"),
                "the compiler does not run the Vauban indexer");
        assertTrue(text.contains("<arg>-Avauban.providesHint=false</arg>"),
                "the Vauban processor advises a provides the application layer makes (BUG-20261024-10)");
    }

    /**
     * BUG-20261025-01: a plugin managed twice makes Maven warn on every build of every application ("must be unique
     * but found duplicate declaration"), and the deploy batching of this repository's releases is no setting of an
     * application: the parent applies it to its own deploy only.
     */
    @Test
    void theApplicationParentManagesEachPluginOnceAndKeepsItsDeploySettingsToItself() throws Exception {
        Element project = pom(ROOT.resolve("vidocq-runtime-parent")).getDocumentElement();

        List<String> managed = elements(project, "build", "pluginManagement", "plugins", "plugin").stream()
                .map(p -> child(p, "artifactId")).toList();
        assertEquals(List.copyOf(new java.util.LinkedHashSet<>(managed)), managed, "a plugin managed twice");
        for (Element plugin : elements(project, "build", "pluginManagement", "plugins", "plugin")) {
            assertFalse(plugin.getTextContent().contains("deployAtEnd"),
                    "applications inherit deployAtEnd from " + child(plugin, "artifactId"));
        }
        Element deploy = elements(project, "build", "plugins", "plugin").stream()
                .filter(p -> "maven-deploy-plugin".equals(child(p, "artifactId")))
                .findFirst().orElseThrow(() -> new AssertionError("the parent's own deploy is not batched"));
        assertEquals("false", child(deploy, "inherited"));
        assertTrue(deploy.getTextContent().contains("true"), "deployAtEnd");
    }

    /**
     * BUG-20261025-02: an application's {@code vauban:modularize}, which a jlink image of Vaadin needs, took its
     * version from {@code ${vauban.version}}, which the parent lost when it stopped being the reactor root.
     */
    @Test
    void theApplicationParentManagesTheVaubanPluginAtTheReactorsVauban() throws Exception {
        Element project = pom(ROOT.resolve("vidocq-runtime-parent")).getDocumentElement();
        String vauban = child(elements(pom(ROOT).getDocumentElement(), "properties").getFirst(), "vauban.version");
        if ("${project.version}".equals(vauban)) { // the monorepo: Vauban is built at the reactor version
            vauban = reactorVersion();
        }

        assertEquals(vauban, child(elements(project, "properties").getFirst(), "vauban.version"),
                "the parent's vauban.version is not the reactor's");
        Element plugin = elements(project, "build", "pluginManagement", "plugins", "plugin").stream()
                .filter(p -> "vauban-maven-plugin".equals(child(p, "artifactId")))
                .findFirst().orElseThrow(() -> new AssertionError("the parent does not manage the Vauban plugin"));
        assertEquals("io.vidocq.jakartaee.vauban", child(plugin, "groupId"));
        assertEquals("${vauban.version}", child(plugin, "version"));
    }

    /**
     * BUG-20261025-06: Eclipse's Maven integration leaves annotation processing off unless the pom turns it on, and its
     * build then writes an application without Vauban's index, which starts without its beans.
     */
    @Test
    void theApplicationParentTurnsEclipseAnnotationProcessingOn() throws Exception {
        Element project = pom(ROOT.resolve("vidocq-runtime-parent")).getDocumentElement();

        assertEquals("jdt_apt", child(elements(project, "properties").getFirst(), "m2e.apt.activation"));
    }

    /**
     * {@code @InjectMock}: Mockito runs as an agent through {@code <argLine>@{argLine} -javaagent:...</argLine>}
     * and {@code dependency:properties}. Without an {@code argLine} property, Surefire passes {@code @{argLine}} as
     * is and the test JVM does not start.
     */
    @Test
    void theApplicationParentLetsMockitoRunAsAnAgent() throws Exception {
        Element project = pom(ROOT.resolve("vidocq-runtime-parent")).getDocumentElement();

        assertFalse(elements(project, "properties", "argLine").isEmpty(), "no argLine property");
        assertTrue(elements(project, "build", "pluginManagement", "plugins", "plugin").stream()
                        .anyMatch(p -> "maven-dependency-plugin".equals(child(p, "artifactId"))
                                && !elements(p, "version").isEmpty()),
                "maven-dependency-plugin has no version");
    }

    /**
     * An application inherits this parent, and {@code ${project.version}} is then the application's version: a
     * version of the parent's own artifacts written that way names an artifact that does not exist (the build-order
     * dependency of the compiler plugin on {@code vidocq-runtime-core-codegen}, 2026-12-05). Comments aside.
     */
    @Test
    void theApplicationParentNeverWritesProjectVersion() throws Exception {
        String text = Files.readString(ROOT.resolve("vidocq-runtime-parent").resolve("pom.xml"))
                .replaceAll("(?s)<!--.*?-->", "");

        assertFalse(text.contains("${project.version}"), "an application reads its own version there");
    }

    /**
     * Vidocq/vidocq#380: a project without the parent imports {@code junit-bom} itself, at the version the scaffolder
     * writes; the parent is the reference of that version.
     */
    @Test
    void theScaffolderImportsTheJunitBomTheParentImports() throws Exception {
        Map<String, String> managed = managedVersions(pom(ROOT.resolve("vidocq-runtime-parent")));

        assertEquals(ProjectScaffolder.JUNIT_BOM_VERSION, managed.get("org.junit:junit-bom"),
                "the parent and the scaffolder name different JUnit BOMs");
    }

    @Test
    void theApplicationParentCarriesNoSettingOfThisRepository() throws Exception {
        String text = Files.readString(ROOT.resolve("vidocq-runtime-parent").resolve("pom.xml"));

        for (String setting : List.of("ci.tck.", "sonar.", "langchain4j", "testcontainers", "arquillian",
                "<profile>", "<module>")) {
            assertFalse(text.contains(setting), "the application parent carries " + setting);
        }
    }

    // -------------------------------------------------------------------------

    private static String reactorVersion() throws Exception {
        return child(pom(ROOT).getDocumentElement(), "version");
    }

    /** {@code groupId:artifactId} of every module a release deploys: no aggregator, nothing under a skip. */
    private static Set<String> publishedArtifacts() throws Exception {
        Set<String> published = new TreeSet<>();
        collect(ROOT, published);
        published.addAll(PROFILE_ONLY);
        return published;
    }

    private static void collect(Path dir, Set<String> published) throws Exception {
        String text = Files.readString(dir.resolve("pom.xml"));
        if (text.contains("<maven.deploy.skip>true</maven.deploy.skip>")) {
            return;
        }
        List<String> modules = modules(dir);
        if (modules.isEmpty()) {
            Element project = pom(dir).getDocumentElement();
            String groupId = child(project, "groupId");
            if (groupId == null) {
                groupId = child(elements(project, "parent").getFirst(), "groupId");
            }
            if (groupId.startsWith(RUNTIME_GROUP)) {
                published.add(groupId + ":" + child(project, "artifactId"));
            }
        }
        for (String module : modules) {
            collect(dir.resolve(module), published);
        }
    }

    /**
     * {@code groupId:artifactId} of every brick module a release publishes: nothing under a deploy or publishing skip,
     * no aggregator, no Maven plugin (a plugin is never a dependency).
     */
    private static Set<String> publishedBrickArtifacts() throws Exception {
        Set<String> published = new TreeSet<>();
        for (Path level : BRICK_LEVELS) {
            collectBricks(level, published);
        }
        return published;
    }

    private static void collectBricks(Path dir, Set<String> published) throws Exception {
        String text = Files.readString(dir.resolve("pom.xml"));
        if (text.contains("<maven.deploy.skip>true</maven.deploy.skip>")
                || text.contains("<skipPublishing>true</skipPublishing>")) {
            return;
        }
        Element project = pom(dir).getDocumentElement();
        List<String> modules = modules(dir);
        String packaging = child(project, "packaging");
        if (modules.isEmpty() && !"pom".equals(packaging) && !"maven-plugin".equals(packaging)) {
            String groupId = child(project, "groupId");
            if (groupId == null) {
                groupId = child(elements(project, "parent").getFirst(), "groupId");
            }
            published.add(groupId + ":" + child(project, "artifactId"));
        }
        for (String module : modules) {
            collectBricks(dir.resolve(module), published);
        }
    }

    /**
     * The profile that holds the repackaged API modules of a brick ({@code ravel-mp-config-api}, ...): every Maven
     * build has it, only the IntelliJ import leaves it out, so its modules are published like the others.
     */
    private static final String REPACKAGED_API_PROFILE = "repackaged-api";

    /** The modules of the pom in {@code dir}: outside its profiles, and of {@link #REPACKAGED_API_PROFILE}. */
    private static List<String> modules(Path dir) throws Exception {
        Element project = pom(dir).getDocumentElement();
        List<Element> declared = new ArrayList<>(elements(project, "modules", "module"));
        for (Element profile : elements(project, "profiles", "profile")) {
            if (REPACKAGED_API_PROFILE.equals(child(profile, "id"))) {
                declared.addAll(elements(profile, "modules", "module"));
            }
        }
        List<String> modules = new ArrayList<>();
        for (Element module : declared) {
            modules.add(module.getTextContent().strip());
        }
        return modules;
    }

    private static Map<String, String> managedVersions(Document pom) {
        Map<String, String> managed = new TreeMap<>();
        for (Element d : elements(pom.getDocumentElement(), "dependencyManagement", "dependencies", "dependency")) {
            managed.put(child(d, "groupId") + ":" + child(d, "artifactId"), child(d, "version"));
        }
        return managed;
    }

    private static Document pom(Path dir) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        return factory.newDocumentBuilder().parse(dir.resolve("pom.xml").toFile());
    }

    /** The elements reached from {@code from} through {@code path}, one child name per step. */
    private static List<Element> elements(Element from, String... path) {
        List<Element> current = List.of(from);
        for (String name : path) {
            List<Element> next = new ArrayList<>();
            for (Element e : current) {
                for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (n instanceof Element c && c.getTagName().equals(name)) {
                        next.add(c);
                    }
                }
            }
            current = next;
        }
        return current;
    }

    private static String child(Element parent, String name) {
        List<Element> found = elements(parent, name);
        return found.isEmpty() ? null : found.getFirst().getTextContent().strip();
    }
}
