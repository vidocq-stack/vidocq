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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261204-43 (Vidocq/vidocq#938): {@code vidocq doctor} passed on a Maven project {@code vidocq create} did not
 * write and that could not start: no plugin, no {@code vidocq.mainModule}, no {@code vidocq-runtime-core}, no
 * {@code module-info.java}. Each is a failure {@code --fix} repairs, and none is reported where a parent, a sibling or
 * a transitive dependency gives it.
 */
class ExistingProjectDoctorTest {

    private static final String RUNTIME = "0.4.0";
    private static final String PLUGIN_CHECK = "Maven plugin";
    private static final String MAIN_MODULE_CHECK = "Main module";
    private static final String CORE_CHECK = "Runtime core";
    private static final String MODULE_CHECK = "Module directives";
    private static final List<String> TO_START = List.of(PLUGIN_CHECK, MAIN_MODULE_CHECK, CORE_CHECK,
            "Config implementation", MODULE_CHECK);

    private static final String PLAIN_HEAD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.acme</groupId>
                <artifactId>plain</artifactId>
                <version>1.0.0-SNAPSHOT</version>
            """;

    /** A project that has nothing of Vidocq. */
    private static final String PLAIN = PLAIN_HEAD + """
                <properties>
                    <!-- the Java of the team -->
                    <maven.compiler.release>25</maven.compiler.release>
                </properties>
                <dependencies>
                    <dependency>
                        <groupId>org.slf4j</groupId>
                        <artifactId>slf4j-api</artifactId>
                        <version>2.0.17</version>
                    </dependency>
                </dependencies>
            </project>
            """;

    private static final String CASSINI = """
                    <dependency>
                        <groupId>io.vidocq.runtime.extensions.jakartaee.core</groupId>
                        <artifactId>vidocq-runtime-cassini-rest-extension</artifactId>
                    </dependency>
            """;

    private static final String CORE = """
                    <dependency>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-core</artifactId>
                    </dependency>
            """;

    /** The MicroProfile Config implementation a project needs to start (#925), which the core does not bring. */
    private static final String RAVEL = """
                    <dependency>
                        <groupId>io.vidocq.runtime.extensions.microprofile</groupId>
                        <artifactId>vidocq-runtime-ravel-config-extension</artifactId>
                    </dependency>
            """;

    /** The line the fix writes for the MicroProfile Config implementation it adds (#925). */
    private static final String RAVEL_REQUIRES =
            "    requires io.vidocq.runtime.extensions.microprofile.ravel; // vidocq:config-ravel\n";

    private static final String BOM = """
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-bom</artifactId>
                            <version>${vidocq.version}</version>
                            <type>pom</type>
                            <scope>import</scope>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            """;

    private static final String PLUGIN = """
                        <plugin>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-maven-plugin</artifactId>
                            <version>0.4.0</version>
                            <extensions>true</extensions>
                        </plugin>
            """;

    private static final String BUILD = "    <build>\n        <plugins>\n" + PLUGIN + "        </plugins>\n    </build>\n";
    private static final String MAIN_MODULE =
            "    <properties>\n        <vidocq.mainModule>com.acme</vidocq.mainModule>\n    </properties>\n";

    @TempDir
    Path dir;

    private Path project;

    @BeforeEach
    void aProjectWithOneResource() throws IOException {
        project = Files.createDirectories(dir.resolve("plain"));
        source(project, "com/acme/HelloResource.java", "package com.acme;\npublic class HelloResource { }\n");
    }

    private static void source(Path project, String file, String content) throws IOException {
        Path source = project.resolve("src/main/java").resolve(file);
        Files.createDirectories(source.getParent());
        Files.writeString(source, content);
    }

    private static void moduleInfo(Path project, String name) throws IOException {
        source(project, "module-info.java", "module " + name + " {\n    requires jakarta.ws.rs;\n"
                + "    requires jakarta.cdi;\n    opens " + name + ";\n}\n");
    }

    private static String dependencies(String... dependencies) {
        return "    <dependencies>\n" + String.join("", dependencies) + "    </dependencies>\n";
    }

    private static Map<String, Diagnostic> check(Path project) {
        return ProjectDoctor.check(ProjectDoctor.read(project, port -> true)).stream()
                .collect(Collectors.toMap(Diagnostic::name, Function.identity()));
    }

    private static List<Diagnostic> failed(Path project) {
        return check(project).values().stream().filter(d -> d.status() == Diagnostic.Status.FAIL).toList();
    }

    private static void assertFixable(Map<String, Diagnostic> checks, String name, String detail, String hint) {
        Diagnostic check = checks.get(name);
        assertNotNull(check, () -> "no check " + name + " in " + checks.keySet());
        assertEquals(Diagnostic.Status.FAIL, check.status(), check.toString());
        assertTrue(check.detail().contains(detail), check.detail());
        assertTrue(check.hint().contains(hint), check.hint());
        assertTrue(check.fixable(), check.toString());
    }

    private String pom() throws IOException {
        return Files.readString(project.resolve("pom.xml"));
    }

    private void pom(String content) throws IOException {
        Files.writeString(project.resolve("pom.xml"), content);
    }

    // -------------------------------------------------------------------------
    // The project of the ticket
    // -------------------------------------------------------------------------

    @Test
    void whatTheApplicationCannotStartWithoutFails() throws IOException {
        pom(PLAIN);
        ExtensionEditor.edit(project, List.of("rest-cassini"), true, RUNTIME, new RecordingReporter());

        Map<String, Diagnostic> checks = check(project);

        assertFixable(checks, PLUGIN_CHECK, "vidocq-runtime-maven-plugin", "No plugin found for prefix 'vidocq'");
        assertFixable(checks, MAIN_MODULE_CHECK, "vidocq.mainModule", "'mainModule'");
        assertFixable(checks, CORE_CHECK, "vidocq-runtime-core", "Module io.vidocq.runtime.core not found");
        assertFixable(checks, "Config implementation", "no extension implements MicroProfile Config",
                "No MicroProfile Config implementation");
        assertFixable(checks, MODULE_CHECK, "no src/main/java/module-info.java", "Java module");
    }

    @Test
    void fixMakesItAnApplicationThatStarts() throws IOException {
        pom(PLAIN);
        ExtensionEditor.edit(project, List.of("rest-cassini"), true, RUNTIME, new RecordingReporter());

        assertTrue(ProjectDoctor.fix(project, RUNTIME, new RecordingReporter()));

        assertEquals(List.of(), failed(project));
        Map<String, Diagnostic> checks = check(project);
        TO_START.forEach(name -> assertEquals(Diagnostic.Status.OK, checks.get(name).status(), name));
        assertEquals(PLAIN_HEAD + """
                    <properties>
                        <!-- the Java of the team -->
                        <maven.compiler.release>25</maven.compiler.release>
                        <vidocq.mainModule>com.acme</vidocq.mainModule>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                            <version>2.0.17</version>
                        </dependency>
                        <dependency>
                            <groupId>io.vidocq.runtime.extensions.jakartaee.core</groupId>
                            <artifactId>vidocq-runtime-cassini-rest-extension</artifactId>
                            <version>0.4.0</version>
                        </dependency>
                        <dependency>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-core</artifactId>
                            <version>0.4.0</version>
                        </dependency>
                        <dependency>
                            <groupId>io.vidocq.runtime.extensions.microprofile</groupId>
                            <artifactId>vidocq-runtime-ravel-config-extension</artifactId>
                            <version>0.4.0</version>
                        </dependency>
                    </dependencies>
                """ + BUILD + "</project>\n", pom());
        String moduleInfo = Files.readString(project.resolve("src/main/java/module-info.java"));
        assertTrue(moduleInfo.startsWith("module com.acme {\n"), moduleInfo);
        assertTrue(moduleInfo.contains("requires jakarta.ws.rs; // vidocq:rest-cassini"), moduleInfo);
        assertTrue(moduleInfo.contains("opens com.acme; // vidocq:rest-cassini"), moduleInfo);

        assertFalse(ProjectDoctor.fix(project, RUNTIME, new RecordingReporter()), "a second fix has nothing to do");
    }

    /** The version goes with the Vidocq version the project is on, not with the tool's. */
    @Test
    void fixWritesTheVersionTheProjectIsOn() throws IOException {
        pom(PLAIN_HEAD + dependencies(CASSINI.replace("        </dependency>",
                "            <version>${vidocq.runtime}</version>\n        </dependency>")) + "</project>\n");

        ProjectDoctor.fix(project, "9.9.9", new RecordingReporter());

        assertFalse(pom().contains("9.9.9"), pom());
        assertEquals(4, pom().split("<version>\\$\\{vidocq\\.runtime}</version>", -1).length - 1, pom());
    }

    // -------------------------------------------------------------------------
    // Version conventions
    // -------------------------------------------------------------------------

    /** Under vidocq-runtime-parent, which manages the plugin, the plugin is its coordinates alone. */
    @Test
    void underTheVidocqParentFixWritesNoVersion() throws IOException {
        pom("""
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-parent</artifactId>
                        <version>0.4.0</version>
                        <relativePath/>
                    </parent>
                    <groupId>com.acme</groupId>
                    <artifactId>plain</artifactId>
                """ + dependencies(CASSINI) + "</project>\n");
        assertEquals(Diagnostic.Status.FAIL, check(project).get(PLUGIN_CHECK).status());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertEquals(List.of(), failed(project));
        assertTrue(pom().contains(dependencies(CASSINI, CORE, RAVEL)), pom());
        assertTrue(pom().contains("""
                            <plugin>
                                <groupId>io.vidocq.runtime</groupId>
                                <artifactId>vidocq-runtime-maven-plugin</artifactId>
                            </plugin>
                """), pom());
        assertTrue(pom().contains("""
                    <artifactId>plain</artifactId>
                    <properties>
                        <vidocq.mainModule>com.acme</vidocq.mainModule>
                    </properties>
                """), pom());
    }

    /** With the BOM, the dependency has no version and the plugin takes the BOM's. */
    @Test
    void withTheBomFixTakesItsVersion() throws IOException {
        pom(PLAIN_HEAD + "    <properties>\n        <vidocq.version>0.4.0</vidocq.version>\n    </properties>\n" + BOM
                + dependencies(CASSINI) + "</project>\n");

        ProjectDoctor.fix(project, "9.9.9", new RecordingReporter());

        assertEquals(List.of(), failed(project));
        assertTrue(pom().contains(dependencies(CASSINI, CORE, RAVEL)), pom());
        assertTrue(pom().contains(PLUGIN.replace("0.4.0", "${vidocq.version}")), pom());
        assertFalse(pom().contains("9.9.9"), pom());
    }

    /** A plugin in pluginManagement alone runs nothing: it must be declared, at the version managed there. */
    @Test
    void aPluginThatIsOnlyManagedFailsAndIsDeclaredWithoutAVersion() throws IOException {
        moduleInfo(project, "com.acme");
        pom(PLAIN_HEAD + MAIN_MODULE + dependencies(CORE, RAVEL) + "    <build>\n        <pluginManagement>\n"
                + "            <plugins>\n" + PLUGIN + "            </plugins>\n        </pluginManagement>\n"
                + "    </build>\n</project>\n");
        assertFixable(check(project), PLUGIN_CHECK, "<build><plugins>", "No plugin found");

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertEquals(Diagnostic.Status.OK, check(project).get(PLUGIN_CHECK).status());
        assertEquals(1, pom().split("<version>0.4.0</version>", -1).length - 1, "managed, not repeated:\n" + pom());
    }

    // -------------------------------------------------------------------------
    // Given elsewhere: no false failure
    // -------------------------------------------------------------------------

    /** A multi-module build whose root gives the plugin, the property, the BOM and the core to its application. */
    @Test
    void whatTheParentPomOfAMultiModuleProjectGivesIsNotMissing() throws IOException {
        Path root = Files.createDirectories(dir.resolve("shop"));
        Files.writeString(root.resolve("pom.xml"), PLAIN_HEAD.replace("plain", "shop")
                + "    <packaging>pom</packaging>\n    <modules>\n        <module>app</module>\n    </modules>\n"
                + MAIN_MODULE + BOM + dependencies(CORE) + BUILD + "</project>\n");
        Path app = Files.createDirectories(root.resolve("app"));
        String pom = """
                <project>
                    <parent>
                        <groupId>com.acme</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>app</artifactId>
                """ + dependencies(CASSINI) + "</project>\n";
        Files.writeString(app.resolve("pom.xml"), pom);
        source(app, "com/acme/HelloResource.java", "package com.acme;\npublic class HelloResource { }\n");
        moduleInfo(app, "com.acme");
        Files.createDirectories(root.resolve(".mvn/wrapper"));
        ProjectScaffolder.writeMavenWrapper(root);

        Map<String, Diagnostic> checks = check(app);
        assertTrue(TO_START.stream().limit(3).allMatch(n -> checks.get(n).status() == Diagnostic.Status.OK),
                checks.toString());

        ProjectDoctor.fix(app, "9.9.9", new RecordingReporter());
        assertEquals(List.of(), failed(app));
        assertFalse(Files.readString(app.resolve("pom.xml")).contains("9.9.9"), "nothing to write at the tool's version");
        assertFalse(Files.readString(app.resolve("pom.xml")).contains("vidocq-runtime-maven-plugin"),
                Files.readString(app.resolve("pom.xml")));
    }

    /** The root of a multi-module build is no application: nothing starts there, and nothing is written there. */
    @Test
    void aParentPomIsNoApplication() throws IOException {
        String pom = PLAIN_HEAD + "    <packaging>pom</packaging>\n" + BOM + "</project>\n";
        pom(pom);

        assertEquals(List.of(), failed(project));
        assertEquals(Diagnostic.Status.OK, check(project).get("Application").status());
        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertFalse(pom().contains("vidocq-runtime-maven-plugin"), pom());
        assertFalse(Files.exists(project.resolve("src/main/java/module-info.java")));
    }

    /** A module another module of the build depends on is a library of the application, which leaves the plugin out. */
    @Test
    void aLibraryOfAMultiModuleBuildIsNoApplication() throws IOException {
        Files.writeString(dir.resolve("pom.xml"), PLAIN_HEAD.replace("plain", "shop") + "    <packaging>pom</packaging>\n"
                + "    <modules>\n        <module>plain</module>\n        <module>app/pom.xml</module>\n"
                + "        <module>gone</module>\n    </modules>\n</project>\n");
        Path app = Files.createDirectories(dir.resolve("app"));
        Files.writeString(app.resolve("pom.xml"), PLAIN_HEAD.replace("plain", "app") + dependencies("""
                        <dependency>
                            <groupId>com.acme</groupId>
                            <artifactId>plain</artifactId>
                            <version>1.0.0-SNAPSHOT</version>
                        </dependency>
                """) + BUILD + "</project>\n");
        moduleInfo(project, "com.acme");
        String pom = PLAIN_HEAD + dependencies(CORE) + "</project>\n";
        pom(pom);

        assertEquals(List.of(), failed(project));
        assertTrue(check(project).get("Application").detail().contains("app"), check(project).toString());
        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertFalse(pom().contains("vidocq-runtime-maven-plugin"), pom());
        assertFalse(pom().contains("vidocq.mainModule"), pom());
    }

    /** The goals also read the main module from the plugin's configuration. */
    @Test
    void aMainModuleInTheConfigurationOfThePluginIsSet() throws IOException {
        moduleInfo(project, "com.acme");
        pom(PLAIN_HEAD + dependencies(CORE) + BUILD.replace("<extensions>true</extensions>", "<extensions>true</extensions>"
                + "<configuration><mainModule>com.acme</mainModule></configuration>") + "</project>\n");

        Diagnostic mainModule = check(project).get(MAIN_MODULE_CHECK);

        assertEquals(Diagnostic.Status.OK, mainModule.status());
        assertEquals("com.acme", mainModule.detail());
    }

    /** A project that keeps its Vidocq build in a profile does so on purpose. */
    @Test
    void whatAProfileGivesIsNotMissing() throws IOException {
        moduleInfo(project, "com.acme");
        pom(PLAIN_HEAD + "    <profiles>\n    <profile>\n    <id>vidocq</id>\n" + MAIN_MODULE + dependencies(CORE, RAVEL) + BUILD
                + "    </profile>\n    </profiles>\n</project>\n");

        Map<String, Diagnostic> checks = check(project);

        TO_START.forEach(name -> assertEquals(Diagnostic.Status.OK, checks.get(name).status(), name));
    }

    /** A launcher project starts the module of a dependency: it has no source, so no module of its own. */
    @Test
    void aProjectWithoutSourcesThatNamesItsMainModuleNeedsNoModuleInfo() throws IOException {
        Files.delete(project.resolve("src/main/java/com/acme/HelloResource.java"));
        pom(PLAIN_HEAD + MAIN_MODULE + dependencies(CORE) + BUILD + "</project>\n");

        assertEquals(Diagnostic.Status.OK, check(project).get(MODULE_CHECK).status());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());
        assertFalse(Files.exists(project.resolve("src/main/java/module-info.java")));
    }

    // -------------------------------------------------------------------------
    // What fix does not write over
    // -------------------------------------------------------------------------

    /** In test scope the core is not there at run time; the scope is the developer's to change. */
    @Test
    void aCoreInTestScopeFailsAndIsLeftToTheDeveloper() throws IOException {
        moduleInfo(project, "com.acme");
        pom(PLAIN_HEAD + MAIN_MODULE + dependencies(CORE.replace("        </dependency>",
                "            <scope>test</scope>\n        </dependency>")) + BUILD + "</project>\n");

        Diagnostic core = check(project).get(CORE_CHECK);

        assertEquals(Diagnostic.Status.FAIL, core.status());
        assertTrue(core.detail().contains("test scope"), core.detail());
        assertFalse(core.fixable());
    }

    /** The name of the module is the one the project already gives: the property, else the sources' package. */
    @Test
    void theModuleTakesTheNameOfTheMainModuleProperty() throws IOException {
        pom(PLAIN_HEAD + MAIN_MODULE.replace("com.acme", "com.acme.shop") + dependencies(CORE) + BUILD + "</project>\n");

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertEquals("module com.acme.shop {\n" + RAVEL_REQUIRES + "}\n",
                Files.readString(project.resolve("src/main/java/module-info.java")));
    }

    @Test
    void theMainModuleIsTheOneModuleInfoDeclares() throws IOException {
        moduleInfo(project, "org.other");
        pom(PLAIN);
        ExtensionEditor.edit(project, List.of("rest-cassini"), true, RUNTIME, new RecordingReporter());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(pom().contains("<vidocq.mainModule>org.other</vidocq.mainModule>"), pom());
    }

    /**
     * The package all the sources share, else what {@code vidocq create} derives from the coordinates, made a valid
     * name.
     */
    @ParameterizedTest
    @CsvSource({
            "com/acme/shop/web/A, com/acme/shop/data/B, plain, com.acme.shop",
            "com/acme/A, com/other/B, my-shop, com.acme.my.shop",
            "com/acme/A, org/other/B, shop-2, com.acme.shop2",
            "com/acme/A, org/other/B, 2048, com.acme.app"})
    void theModuleIsNamedAfterTheSourcesElseTheCoordinates(String first, String second, String artifactId, String name)
            throws IOException {
        Files.delete(project.resolve("src/main/java/com/acme/HelloResource.java"));
        source(project, first + ".java", "");
        source(project, second + ".java", "");
        pom(PLAIN_HEAD.replace("plain", artifactId) + dependencies(CORE) + "</project>\n");

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertEquals("module " + name + " {\n" + RAVEL_REQUIRES + "}\n",
                Files.readString(project.resolve("src/main/java/module-info.java")));
        assertTrue(pom().contains("<vidocq.mainModule>" + name + "</vidocq.mainModule>"), pom());
    }

    /** A named module holds no class of the unnamed package: the project would not compile any more. */
    @Test
    void aClassWithoutAPackageKeepsModuleInfoUnwritten() throws IOException {
        source(project, "Main.java", "public class Main { }\n");
        pom(PLAIN_HEAD + dependencies(CORE) + "</project>\n");
        RecordingReporter reporter = new RecordingReporter();

        ProjectDoctor.fix(project, RUNTIME, reporter);

        assertFalse(Files.exists(project.resolve("src/main/java/module-info.java")));
        assertFalse(pom().contains("vidocq.mainModule"), "no module to name:\n" + pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("warning: ") && l.contains("Main.java")),
                reporter.lines.toString());
    }

    // -------------------------------------------------------------------------
    // What the poms alone do not tell
    // -------------------------------------------------------------------------

    private static Diagnostic core(Path project, DoctorFacts.Extensions resolved) {
        return ProjectDoctor.check(ProjectDoctor.read(project, port -> true), resolved).stream()
                .filter(d -> d.name().equals(CORE_CHECK)).findFirst().orElseThrow();
    }

    /** The runtime another dependency brings is neither missing nor added. */
    @Test
    void aTransitiveCoreIsNotMissing() throws IOException {
        pom(PLAIN_HEAD + MAIN_MODULE + dependencies(CASSINI.replace("</artifactId>\n",
                "</artifactId>\n            <version>0.4.0</version>\n")) + BUILD + "</project>\n");
        moduleInfo(project, "com.acme");
        DoctorFacts.Extensions resolved = DoctorFacts.Extensions.found(1, List.of(), true);

        assertEquals(Diagnostic.Status.OK, core(project, resolved).status());

        ProjectDoctor.fix(project, RUNTIME, () -> resolved, new RecordingReporter());
        assertFalse(pom().contains("vidocq-runtime-core<"), pom());
    }

    /** The dependencies of a project that does not resolve may bring the runtime: no failure, and a harmless fix. */
    @Test
    void aFailedResolutionWarnsAndFixDeclaresTheCore() throws IOException {
        pom(PLAIN_HEAD + dependencies(CASSINI) + "</project>\n");
        DoctorFacts.Extensions failed = DoctorFacts.Extensions.failed("no network");

        Diagnostic core = core(project, failed);
        assertEquals(Diagnostic.Status.WARN, core.status());
        assertTrue(core.fixable());

        ProjectDoctor.fix(project, RUNTIME, () -> failed, new RecordingReporter());
        assertTrue(pom().contains("<artifactId>vidocq-runtime-core</artifactId>"), pom());
    }

    /**
     * The resolution may run Maven: a project that declares the runtime and its MicroProfile Config implementation is
     * not worth it.
     */
    @Test
    void theResolutionIsNotAskedForWhenTheCoreIsDeclared() throws IOException {
        pom(PLAIN_HEAD + dependencies(CORE, RAVEL) + "</project>\n");

        assertTrue(ProjectDoctor.fix(project, RUNTIME, () -> {
            throw new AssertionError("nothing to resolve");
        }, new RecordingReporter()));
    }

    /** A parent nobody downloaded yet may give the plugin and the property: warned, and left to the developer. */
    @Test
    void aParentThatCannotBeReadWarnsAndKeepsThePomAsItIs() throws IOException {
        pom("""
                <project>
                    <parent>
                        <groupId>com.acme.nowhere</groupId>
                        <artifactId>acme-parent</artifactId>
                        <version>7</version>
                        <relativePath/>
                    </parent>
                    <artifactId>plain</artifactId>
                """ + dependencies(CORE) + "</project>\n");

        Map<String, Diagnostic> checks = check(project);
        for (String name : List.of(PLUGIN_CHECK, MAIN_MODULE_CHECK)) {
            assertEquals(Diagnostic.Status.WARN, checks.get(name).status(), name);
            assertFalse(checks.get(name).fixable(), name);
            assertTrue(checks.get(name).detail().contains("com.acme.nowhere:acme-parent:7"), checks.get(name).detail());
        }

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());
        assertFalse(pom().contains("vidocq-runtime-maven-plugin"), pom());
        assertFalse(pom().contains("vidocq.mainModule"), pom());
        assertTrue(Files.exists(project.resolve("src/main/java/module-info.java")), "no pom gives a module-info.java");
    }

    /** What {@code vidocq extension add} tells, so that the developer does not stop there. */
    @Test
    void theProjectThatIsNoApplicationYetIsNamedWithWhatItLacks() throws IOException {
        pom(PLAIN_HEAD + dependencies(CASSINI) + "</project>\n");
        assertEquals("This project is not a Vidocq application yet and does not start: it lacks"
                + " vidocq-runtime-maven-plugin, vidocq.mainModule, module-info.java, vidocq-runtime-core.",
                ProjectDoctor.notAnApplicationYet(project).orElseThrow());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());
        assertTrue(ProjectDoctor.notAnApplicationYet(project).isEmpty());
        assertTrue(ProjectDoctor.notAnApplicationYet(dir).isEmpty(), "no pom.xml: nothing to say");
    }
}
