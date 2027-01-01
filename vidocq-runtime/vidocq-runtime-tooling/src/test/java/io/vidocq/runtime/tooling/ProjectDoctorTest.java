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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.constant.ModuleDesc;
import java.lang.constant.PackageDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#339 (evolution 3): {@code vidocq doctor} checks the project as well as the machine — codegen
 * bundles, the Vauban indexer, the {@code module-info.java} directives, Maven, the HTTP port — and {@code --fix}
 * repairs what the tooling knows how to.
 */
class ProjectDoctorTest {

    private static final String RUNTIME = "0.4.0";
    private static final String CODEGEN = "vidocq-runtime-cassini-rest-extension-codegen";

    /** A parent before 0.4.0, whose projects wire their codegen bundles themselves. */
    private static final String OLD_PARENT = "0.3.0";

    private static Path create(Path dir, Set<String> extensions, boolean main) throws IOException {
        return create(dir, extensions, main, null);
    }

    private static Path create(Path dir, Set<String> extensions, boolean main, String parentVersion)
            throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo", extensions, parentVersion,
                main), dir, RUNTIME, new RecordingReporter());
        return dir.resolve("demo");
    }

    /** A project under {@code vidocq-runtime-parent}, as {@code vidocq create --with-parent} writes it (#380). */
    private static Path createWithParent(Path dir, Set<String> extensions) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo", extensions, null, false,
                false, true), dir, RUNTIME, new RecordingReporter());
        return dir.resolve("demo");
    }

    private static Map<String, Diagnostic> check(Path project) {
        return byName(ProjectDoctor.check(ProjectDoctor.read(project, port -> true)));
    }

    private static Map<String, Diagnostic> byName(List<Diagnostic> diagnostics) {
        return diagnostics.stream().collect(Collectors.toMap(Diagnostic::name, Function.identity()));
    }

    private static void edit(Path file, String from, String to) throws IOException {
        String text = Files.readString(file);
        assertTrue(text.contains(from), from + " not in:\n" + text);
        Files.writeString(file, text.replace(from, to));
    }

    // -------------------------------------------------------------------------
    // A created project
    // -------------------------------------------------------------------------

    /** What {@code vidocq create} writes is healthy: every check of {@code vidocq doctor} passes, none warns. */
    @Test
    void aCreatedProjectReportsNoWarning(@TempDir Path dir) throws IOException {
        for (var extensions : List.of(Set.of("rest-cassini"), Set.<String>of())) {
            Path parent = dir.resolve(extensions.isEmpty() ? "plain" : "rest");
            ProjectScaffolder.scaffold(ProjectSpec.of("demo", "com.acme", "com.acme.demo", extensions, null,
                    extensions.isEmpty(), "--package"), parent, RUNTIME, new RecordingReporter());
            Path project = parent.resolve("demo");
            DoctorContext environment = DoctorFacts.gather(project, System.getProperty("java.home"),
                    () -> DoctorFacts.Extensions.found(extensions.size()));

            List<Diagnostic> all = Stream.concat(Diagnostics.run(environment).stream(),
                    ProjectDoctor.check(ProjectDoctor.read(project, port -> true)).stream()).toList();

            assertEquals(List.of(), all.stream().filter(d -> d.status() != Diagnostic.Status.OK).toList(),
                    extensions.toString());
        }
    }

    @Test
    void theProjectChecksAreNamed(@TempDir Path dir) throws IOException {
        assertEquals(Set.of("Maven plugin", "Main module", "Runtime core", "Config implementation", "Codegen bundles",
                "Vauban indexer", "Dependency codegen", "Module directives", "Dev services", "Maven version",
                "HTTP port"), check(create(dir, Set.of("config-ravel", "rest-cassini"), false)).keySet());
    }

    /**
     * The runtime reads its configuration through MicroProfile Config and brings no implementation (#925): a project
     * that declares no extension implementing it cannot start, and the doctor says which one to add.
     */
    @Test
    void aProjectWithoutAConfigImplementationFails(@TempDir Path dir) throws IOException {
        Diagnostic config = check(create(dir, Set.of("rest-cassini"), false)).get("Config implementation");

        assertEquals(Diagnostic.Status.FAIL, config.status(), config.toString());
        assertTrue(config.hint().contains("vidocq extension add config-ravel"), config.hint());
    }

    @Test
    void aProjectDeclaringConfigRavelHasAConfigImplementation(@TempDir Path dir) throws IOException {
        Diagnostic config = check(create(dir, Set.of("config-ravel", "rest-cassini"), false))
                .get("Config implementation");

        assertEquals(Diagnostic.Status.OK, config.status(), config.toString());
    }

    // -------------------------------------------------------------------------
    // Dependency codegen (vidocq:generate)
    // -------------------------------------------------------------------------

    /** From 0.4.0 the parent runs vidocq:generate on every build: a created project needs nothing of its own. */
    @Test
    void theParentRunsTheDependencyCodegen(@TempDir Path dir) throws IOException {
        Diagnostic d = check(createWithParent(dir, Set.of("rest-cassini"))).get("Dependency codegen");

        assertEquals(Diagnostic.Status.OK, d.status());
        assertTrue(d.detail().contains("vidocq-runtime-parent"), d.detail());
    }

    /** Vidocq/vidocq#380: without the parent, the plugin declared as a build extension binds vidocq:generate itself. */
    @Test
    void thePluginRunsTheDependencyCodegenWithoutTheParent(@TempDir Path dir) throws IOException {
        Diagnostic d = check(create(dir, Set.of("rest-cassini"), false)).get("Dependency codegen");

        assertEquals(Diagnostic.Status.OK, d.status());
        assertTrue(d.detail().contains("build extension"), d.detail());
    }

    @Test
    void anOlderParentLeavesTheDependencyJarsAsTheyAre(@TempDir Path dir) throws IOException {
        Diagnostic d = check(create(dir, Set.of("rest-cassini"), false, OLD_PARENT)).get("Dependency codegen");

        assertEquals(Diagnostic.Status.WARN, d.status());
        assertTrue(d.hint().contains("<goal>generate</goal>"), d.hint());
    }

    /** 0.4.0-RC1 came before the parent bound the goal. */
    @Test
    void theFirstReleaseCandidateDoesNotRunIt() {
        assertFalse(ProjectScaffolder.parentRunsGenerate("0.4.0-RC1"));
        assertTrue(ProjectScaffolder.parentRunsGenerate("0.4.0-RC2"));
        assertTrue(ProjectScaffolder.parentRunsGenerate("0.4.0-SNAPSHOT"));
        assertTrue(ProjectScaffolder.parentRunsGenerate("0.4.0"));
        assertTrue(ProjectScaffolder.parentRunsGenerate("1.0.0"));
        assertFalse(ProjectScaffolder.parentRunsGenerate("0.3.0"));
    }

    @Test
    void anExecutionOfItsOwnRunsItUnderAnOlderParent(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false, OLD_PARENT);
        edit(project.resolve("pom.xml"), "<goal>package</goal>", "<goal>generate</goal><goal>package</goal>");

        assertEquals(Diagnostic.Status.OK, check(project).get("Dependency codegen").status());
    }

    @Test
    void skippingItIsAWarning(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false);
        edit(project.resolve("pom.xml"), "<properties>",
                "<properties>\n        <vidocq.generate.skip>true</vidocq.generate.skip>");

        Diagnostic d = check(project).get("Dependency codegen");

        assertEquals(Diagnostic.Status.WARN, d.status());
        assertTrue(d.detail().contains("vidocq.generate.skip"), d.detail());
    }

    // -------------------------------------------------------------------------
    // JWT verification
    // -------------------------------------------------------------------------

    /**
     * BUG-20261031-09: the Keycloak dev service sets the verification keys under vidocq dev and the tests only; an
     * application with JWT and none of them in its configuration would reject every token in production.
     */
    @Test
    void jwtWithoutAVerificationKeyWarnsUntilTheApplicationSetsOne(@TempDir Path dir) throws IOException {
        assertFalse(check(create(dir.resolve("rest"), Set.of("rest-cassini"), false)).containsKey("JWT verification"));
        Path project = create(dir.resolve("jwt"), Set.of("jwt-cervantes"), false);

        Diagnostic jwt = check(project).get("JWT verification");
        assertEquals(Diagnostic.Status.WARN, jwt.status());
        assertTrue(jwt.detail().contains("mp.jwt.verify.publickey.location"), jwt.detail());
        assertFalse(jwt.fixable(), "only the application knows its identity provider");

        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.writeString(config, Files.readString(config)
                + "%prod.mp.jwt.verify.publickey.location=https://idp.example.com/certs\n");
        assertEquals(Diagnostic.Status.OK, check(project).get("JWT verification").status());
    }

    // -------------------------------------------------------------------------
    // Dev services
    // -------------------------------------------------------------------------

    /**
     * BUG-20261031-05, -06, -07: the tutorial's project, whose pool came before `extension add` wired its dev
     * service, has no provider, no test host and no driver; doctor names each and --fix writes them.
     */
    @Test
    void aDevServiceWithoutWhatItNeedsWarnsAndIsFixed(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("pool-mansart"), false);
        assertEquals(Diagnostic.Status.OK, check(project).get("Dev services").status());
        Path pom = project.resolve("pom.xml");
        String unwired = DevServiceWiring.unwire(Files.readString(pom), "pool-mansart", List.of(),
                new RecordingReporter()).pom();
        Files.writeString(pom, PomEditor.remove(unwired, new ExtensionCoordinate("org.postgresql", "postgresql")).pom());

        Diagnostic devServices = check(project).get("Dev services");
        assertEquals(Diagnostic.Status.WARN, devServices.status());
        assertTrue(devServices.detail().contains("vidocq-runtime-devservice-postgres")
                && devServices.detail().contains("vidocq-runtime-devservices-junit")
                && devServices.detail().contains("org.postgresql:postgresql"), devServices.detail());
        assertTrue(devServices.fixable());

        assertTrue(ProjectDoctor.fix(project, RUNTIME, new RecordingReporter()));

        assertEquals(Diagnostic.Status.OK, check(project).get("Dev services").status());
    }

    /** The pool's project without its dev service, its provider, its test host nor its driver, and {@code url}. */
    private static Path poolWithoutDevService(Path dir, String url) throws IOException {
        Path project = create(dir, Set.of("pool-mansart"), false);
        Path pom = project.resolve("pom.xml");
        String unwired = DevServiceWiring.unwire(Files.readString(pom), "pool-mansart", List.of(),
                new RecordingReporter()).pom();
        ExtensionCoordinate driver = new ExtensionCoordinate("org.postgresql", "postgresql");
        Files.writeString(pom, PomEditor.remove(unwired, driver).pom());
        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.writeString(config, Files.readString(config) + "vidocq.pool.url=" + url + "\n");
        return project;
    }

    /**
     * BUG-20270101-13: the PostgreSQL dev service does not start on a configured H2 URL ("not started:
     * vidocq.pool.url is jdbc:h2"), so the doctor neither asks for it nor writes it, nor its driver.
     */
    @Test
    void aPoolOnAnotherDatabasesUrlNeedsNoDevService(@TempDir Path dir) throws IOException {
        for (String url : List.of("jdbc:h2:mem:demo;DB_CLOSE_DELAY=-1", "JDBC:MARIADB://db:3306/demo")) {
            Path project = poolWithoutDevService(dir.resolve(url.substring(5, 7)), url);

            Diagnostic devServices = check(project).get("Dev services");
            assertEquals(Diagnostic.Status.OK, devServices.status(), url + ": " + devServices);
            assertEquals("none needed for pool-mansart, whose configured URL names another database",
                    devServices.detail());

            ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());
            String pom = Files.readString(project.resolve("pom.xml"));
            assertFalse(pom.contains("vidocq-runtime-devservice-postgres") || pom.contains("<groupId>org.postgresql")
                    || pom.contains(DevServiceWiring.JUNIT_HOST.artifactId()), url + ":\n" + pom);
        }
    }

    /** The other dev services of the project are still counted, and the pool's is named apart. */
    @Test
    void aPoolOnAnotherDatabasesUrlIsNamedBesideTheOtherDevServices(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("pool-mansart", "jwt-cervantes"), false);
        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.writeString(config, Files.readString(config) + "vidocq.pool.url=jdbc:h2:mem:demo\n");

        assertEquals("1 wired for vidocq dev, vidocq test and mvn test; none needed for pool-mansart, whose configured"
                + " URL names another database", check(project).get("Dev services").detail());
    }

    /** A PostgreSQL URL, its wrapper drivers' or one the dev host cannot read still wants the dev service. */
    @Test
    void aPoolOnAPostgresOrAnUnreadableUrlStillWantsItsDevService(@TempDir Path dir) throws IOException {
        List<String> urls = List.of("jdbc:postgresql://db:5432/demo", "jdbc:otel:postgresql://db/demo",
                "${DATABASE_URL}", "jdbc:");
        for (int i = 0; i < urls.size(); i++) {
            Path project = poolWithoutDevService(dir.resolve("p" + i), urls.get(i));
            assertEquals(Diagnostic.Status.WARN, check(project).get("Dev services").status(), urls.get(i));
        }
    }

    /**
     * The dev service reads {@code application.properties} and the {@code conf/vidocq.properties} of the working
     * directory too, and a profile may set its own URL: a PostgreSQL URL in any of them keeps it wanted.
     */
    @Test
    void aPostgresUrlInAnotherFileOrProfileKeepsTheDevServiceWanted(@TempDir Path dir) throws IOException {
        Map<String, String> elsewhere = Map.of(
                "src/main/resources/application.properties", "vidocq.pool.url=jdbc:postgresql://db/demo\n",
                "conf/vidocq.properties", "vidocq.pool.url=jdbc:postgresql://db/demo\n",
                "src/main/resources/vidocq.properties", "%dev.vidocq.pool.url=jdbc:postgresql://db/demo\n");
        int i = 0;
        for (Map.Entry<String, String> file : elsewhere.entrySet()) {
            Path project = poolWithoutDevService(dir.resolve("p" + i++), "jdbc:h2:mem:demo");
            Path path = project.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            String before = Files.exists(path) ? Files.readString(path) : "";
            Files.writeString(path, before + file.getValue());

            assertEquals(Diagnostic.Status.WARN, check(project).get("Dev services").status(), file.getKey());
        }
    }

    /** A named datasource the dev service serves keeps it wanted, even with the default pool on H2. */
    @Test
    void aNamedPostgresDatasourceKeepsTheDevServiceWanted(@TempDir Path dir) throws IOException {
        Path project = poolWithoutDevService(dir, "jdbc:h2:mem:demo");
        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.writeString(config, Files.readString(config) + "vidocq.dev.postgres.datasources=audit\n");

        assertEquals(Diagnostic.Status.WARN, check(project).get("Dev services").status());

        Files.writeString(config, Files.readString(config) + "vidocq.pool.audit.url=jdbc:h2:mem:audit\n");
        assertEquals(Diagnostic.Status.OK, check(project).get("Dev services").status());
    }

    @Test
    void outsideAVidocqProjectThereIsNothingToCheck(@TempDir Path dir) throws IOException {
        assertNull(ProjectDoctor.read(dir, port -> true));
        Files.writeString(dir.resolve("pom.xml"), "<project><artifactId>other</artifactId></project>");
        assertNull(ProjectDoctor.read(dir, port -> true));
        assertEquals(List.of(), ProjectDoctor.check(null));
    }

    // -------------------------------------------------------------------------
    // Codegen bundles
    // -------------------------------------------------------------------------

    @Test
    void aMissingCodegenBundleFailsAndIsFixed(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false, OLD_PARENT);
        Path pom = project.resolve("pom.xml");
        removePath(pom, CODEGEN);

        Diagnostic codegen = check(project).get("Codegen bundles");
        assertEquals(Diagnostic.Status.FAIL, codegen.status());
        assertTrue(codegen.detail().contains("rest-cassini: " + CODEGEN), codegen.detail());
        assertTrue(codegen.fixable());

        RecordingReporter reporter = new RecordingReporter();
        assertTrue(ProjectDoctor.fix(project, RUNTIME, reporter));

        assertEquals(Diagnostic.Status.OK, check(project).get("Codegen bundles").status());
        assertTrue(Files.readString(pom).contains("<artifactId>" + CODEGEN + "</artifactId>"));
        // Before 0.4.0 no BOM versions it: the path carries the parent's runtime version.
        String fixed = Files.readString(pom);
        int at = fixed.indexOf("<artifactId>" + CODEGEN + "</artifactId>");
        assertTrue(fixed.substring(at, fixed.indexOf("</path>", at)).contains("<version>" + OLD_PARENT + "</version>"),
                fixed);
        assertTrue(reporter.lines.stream().anyMatch(l -> l.contains("Wired " + CODEGEN)), reporter.lines.toString());
    }

    /** From 0.4.0 the plugin, a build extension, puts the bundles on the processor path itself (#339). */
    @Test
    void underAParentFrom040TheCodegenBundlesAreThePluginsJob(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("config-ravel", "rest-cassini"), false);
        Path pom = project.resolve("pom.xml");
        // vidocq create writes no codegen path there; add processor paths that replace the parent's.
        edit(pom, "    </plugins>\n    </build>", """
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <configuration>
                                <annotationProcessorPaths>
                                    <path>
                                        <groupId>org.mapstruct</groupId>
                                        <artifactId>mapstruct-processor</artifactId>
                                        <version>1.6.3</version>
                                    </path>
                                </annotationProcessorPaths>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>""");
        String before = Files.readString(pom);

        Map<String, Diagnostic> checks = check(project);
        assertEquals(Diagnostic.Status.OK, checks.get("Codegen bundles").status());
        assertTrue(checks.get("Codegen bundles").detail().contains("wired by vidocq-runtime-maven-plugin"));
        assertEquals(Diagnostic.Status.OK, checks.get("Vauban indexer").status());

        assertFalse(ProjectDoctor.fix(project, RUNTIME, new RecordingReporter()));
        assertEquals(before, Files.readString(pom));
    }

    @Test
    void thePluginWiresTheCodegenUnderA040ParentOrAsABuildExtension() {
        String parent = "<project><parent><groupId>io.vidocq.runtime</groupId>"
                + "<artifactId>vidocq-runtime-parent</artifactId><version>%s</version></parent>%s</project>";
        String plugin = "<build><plugins><plugin><groupId>io.vidocq.runtime</groupId>"
                + "<artifactId>vidocq-runtime-maven-plugin</artifactId>%s</plugin></plugins></build>";
        assertTrue(PomDependencies.codegenWiredByPlugin(parent.formatted("0.4.0", "")));
        assertTrue(PomDependencies.codegenWiredByPlugin(parent.formatted("0.4.0-SNAPSHOT", "")));
        assertFalse(PomDependencies.codegenWiredByPlugin(parent.formatted("0.3.0", "")));
        assertFalse(PomDependencies.codegenWiredByPlugin(parent.formatted("0.3.0", plugin.formatted(""))));
        assertTrue(PomDependencies.codegenWiredByPlugin(
                "<project>" + plugin.formatted("<extensions> true </extensions>") + "</project>"));
        assertFalse(PomDependencies.codegenWiredByPlugin("<project>" + plugin.formatted("") + "</project>"));
    }

    @Test
    void aCodegenBundleWithoutItsExtensionWarnsAndIsRemoved(@TempDir Path dir) throws IOException {
        // A parent before 0.4.0, where the project lists its codegen paths itself.
        Path project = create(dir, Set.of("rest-cassini"), false, OLD_PARENT);
        Path pom = project.resolve("pom.xml");
        removeDependency(pom, "vidocq-runtime-cassini-rest-extension");

        Diagnostic codegen = check(project).get("Codegen bundles");
        assertEquals(Diagnostic.Status.WARN, codegen.status());
        assertTrue(codegen.detail().contains(CODEGEN + " without its extension"), codegen.detail());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertFalse(Files.readString(pom).contains(CODEGEN), Files.readString(pom));
        assertEquals(Diagnostic.Status.OK, check(project).get("Codegen bundles").status());
    }

    /** BUG-20261204-72: the WebSocket extension brings the Servlet one, whose bundle is then no leftover. */
    @Test
    void theBundleOfAnExtensionADeclaredOneBringsIsKept(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("servlet-foy", "websocket-foy"), false, OLD_PARENT);
        Path pom = project.resolve("pom.xml");
        removeDependency(pom, "vidocq-runtime-foy-servlet-extension");

        assertEquals(Diagnostic.Status.OK, check(project).get("Codegen bundles").status());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(pom).contains("vidocq-runtime-foy-servlet-extension-codegen"),
                Files.readString(pom));
    }

    // -------------------------------------------------------------------------
    // Vauban indexer
    // -------------------------------------------------------------------------

    /** Processor paths that replace the parent's drop the Vauban indexer (BUG-20261023-02). */
    @Test
    void processorPathsThatReplaceTheParentsFailAndAreMadeToAppend(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false, OLD_PARENT);
        Path pom = project.resolve("pom.xml");
        edit(pom, "<annotationProcessorPaths combine.children=\"append\">", "<annotationProcessorPaths>");

        Diagnostic indexer = check(project).get("Vauban indexer");
        assertEquals(Diagnostic.Status.FAIL, indexer.status());
        assertTrue(indexer.fixable());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(pom).contains("<annotationProcessorPaths combine.children=\"append\">"));
        assertFalse(Files.readString(pom).contains("<artifactId>vidocq-runtime-core-codegen</artifactId>"),
                "the parent's entry is kept, not copied");
        assertEquals(Diagnostic.Status.OK, check(project).get("Vauban indexer").status());
    }

    /**
     * An application that keeps its own parent, and does not load the plugin as a build extension, declares the
     * indexer itself (#47).
     */
    @Test
    void withoutTheVidocqParentTheIndexerMustBeDeclared(@TempDir Path dir) throws IOException {
        Path project = createWithParent(dir, Set.of("rest-cassini"));
        Path pom = project.resolve("pom.xml");
        String text = Files.readString(pom);
        int start = text.indexOf("<parent>");
        int end = text.indexOf("</parent>") + "</parent>".length();
        Files.writeString(pom, text.substring(0, start) + "<parent>\n        <groupId>com.acme</groupId>\n"
                + "        <artifactId>acme-parent</artifactId>\n        <version>1</version>\n    </parent>"
                + text.substring(end));

        Diagnostic indexer = check(project).get("Vauban indexer");
        assertEquals(Diagnostic.Status.FAIL, indexer.status());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        String fixed = Files.readString(pom);
        assertTrue(fixed.contains("<artifactId>vidocq-runtime-core-codegen</artifactId>\n"), fixed);
        assertTrue(fixed.contains("<version>" + RUNTIME + "</version>"), "no BOM: the path is versioned\n" + fixed);
        assertEquals(Diagnostic.Status.OK, check(project).get("Vauban indexer").status());
    }

    // -------------------------------------------------------------------------
    // Module directives
    // -------------------------------------------------------------------------

    /**
     * BUG-20270101-58: the {@code requires} of an extension's own Java module is needed only when the application uses
     * its API, and then javac says so; {@code vidocq:check-module-info} does not ask for it, and the application starts
     * without it (every module of the module path is resolved). Doctor warns, and no longer says the build fails.
     */
    @Test
    void aMissingRequiresOfTheExtensionModuleWarnsAndIsAddedWithItsMarker(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), true);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        String text = Files.readString(moduleInfo);
        Files.writeString(moduleInfo, text.lines().filter(l -> !l.contains("io.vidocq.runtime.extensions.jakartaee.cassini"))
                .collect(Collectors.joining("\n", "", "\n")));

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.WARN, directives.status(), directives.detail());
        assertTrue(directives.detail().contains("rest-cassini: requires io.vidocq.runtime.extensions.jakartaee.cassini"), directives.detail());
        assertFalse(directives.hint().contains("check-module-info fails"), directives.hint());
        assertTrue(directives.fixable());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(moduleInfo).contains("requires io.vidocq.runtime.extensions.jakartaee.cassini; // vidocq:rest-cassini"),
                Files.readString(moduleInfo));
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /** BUG-20270101-58: a created project without {@code requires} of Ravel builds and starts; doctor fails nothing. */
    @Test
    void aProjectThatDoesNotRequireRavelIsNotFailed(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("config-ravel"), true);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        String text = Files.readString(moduleInfo);
        assertTrue(text.contains("io.vidocq.runtime.extensions.microprofile.ravel"), text);
        Files.writeString(moduleInfo, text.lines().filter(l -> !l.contains("io.vidocq.runtime.extensions.microprofile.ravel"))
                .collect(Collectors.joining("\n", "", "\n")));

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.WARN, directives.status(), directives.detail());
        assertTrue(directives.detail().contains("config-ravel: requires io.vidocq.runtime.extensions.microprofile.ravel"),
                directives.detail());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /**
     * BUG-20261031-01: {@code vidocq doctor} said ✔ while {@code vidocq:check-module-info} failed the build on a
     * migration package left closed. Both now ask for the {@code opens} of the resource packages an extension reads,
     * and {@code --fix} writes it.
     */
    @Test
    void aClosedMigrationPackageFailsAndIsOpened(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("migration-vdsmlt"), true);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        edit(moduleInfo, "    opens db.migration; // vidocq:migration-vdsmlt\n", "");
        Path migration = project.resolve("src/main/resources/db/migration/V1__books.sql");
        Files.writeString(migration, "create table book (id bigint primary key);\n");

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.FAIL, directives.status());
        assertTrue(directives.detail().contains("migration-vdsmlt: opens db.migration"), directives.detail());
        assertTrue(directives.fixable());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(moduleInfo).contains("opens db.migration; // vidocq:migration-vdsmlt"),
                Files.readString(moduleInfo));
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /**
     * BUG-20261115-10: {@code vidocq:check-module-info} asks for the {@code opens} of a sub-folder of a resource
     * package (VDSMLT reads {@code db/migration} and every folder below it, BUG-20261115-06), and its message sends
     * the user to {@code vidocq doctor --fix}. Doctor now asks for it too, and {@code --fix} writes it; a folder
     * holding code is left to the checks that read the classes.
     */
    @Test
    void aClosedSubFolderOfAResourcePackageFailsAndIsOpened(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("migration-vdsmlt"), true);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        Path changes = Files.createDirectories(project.resolve("src/main/resources/db/migration/changes"));
        Files.writeString(changes.resolve("V1__things.sql"), "create table things (id int);\n");
        Files.createDirectories(project.resolve("src/main/resources/db/migration/empty"));

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.FAIL, directives.status());
        assertTrue(directives.detail().contains("migration-vdsmlt: opens db.migration.changes"),
                directives.detail());
        assertFalse(directives.detail().contains("db.migration.empty"), directives.detail());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(moduleInfo).contains("opens db.migration.changes; // vidocq:migration-vdsmlt"),
                Files.readString(moduleInfo));
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /**
     * BUG-20261031-01, second part: with compiled classes, {@code doctor} runs the check of {@code check-module-info} on
     * the packages the runtime reaches by reflection, and {@code --fix} opens them as {@code complete-module-info}
     * does. The check reads {@code module-info.java} too, so the fix is seen before the next compile.
     */
    @Test
    void aPackageReachedByReflectionAndClosedFailsAndIsOpened(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), true);
        Path classes = project.resolve("target/classes");
        writeClass(classes, ClassDesc.of("com.acme.demo.book.Book"),
                cb -> cb.withField("title", ConstantDescs.CD_String, ClassFile.ACC_PRIVATE));
        writeClass(classes, ClassDesc.of("com.acme.demo.BookResource"), cb -> {
            cb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(ClassDesc.of("jakarta.ws.rs.Path"),
                    AnnotationElement.ofString("value", "/books"))));
            cb.withMethodBody("one", MethodTypeDesc.of(ClassDesc.of("com.acme.demo.book.Book")), ClassFile.ACC_PUBLIC,
                    code -> code.aconst_null().areturn());
        });
        Files.write(classes.resolve("module-info.class"), ClassFile.of().buildModule(
                ModuleAttribute.of(ModuleDesc.of("com.acme.demo"), mb -> mb
                        .requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)
                        .opens(PackageDesc.of("com.acme.demo"), 0))));

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.FAIL, directives.status());
        assertTrue(directives.detail().contains("opens com.acme.demo.book"), directives.detail());
        assertTrue(directives.fixable());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        assertTrue(Files.readString(moduleInfo).contains("    opens com.acme.demo.book;"), Files.readString(moduleInfo));
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /** Without compiled classes, the packages reached by reflection cannot be read: the check says to compile. */
    @Test
    void withoutCompiledClassesTheReflectedPackagesWaitForACompile(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), true);

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.OK, directives.status());
        assertTrue(directives.detail().contains("compile"), directives.detail());
    }

    /**
     * The check names no count of extensions: the pom's catalog extensions (8 in the tutorial, {@code jdbc-telemetry}
     * included) are not the {@code VidocqExtension} providers the Extensions check counts (7), and two numbers side
     * by side read as a contradiction.
     */
    @Test
    void theModuleDirectivesCheckCountsNoExtensions(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), true);

        assertFalse(check(project).get("Module directives").detail().matches(".*\\d+ extensions?.*"),
                check(project).get("Module directives").detail());
    }

    private static void writeClass(Path classes, ClassDesc type, Consumer<ClassBuilder> body) throws IOException {
        Path file = classes.resolve(type.packageName().replace('.', '/')).resolve(type.displayName() + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, ClassFile.of().build(type, body));
    }

    /** BUG-20261031-03: a created project with a migration extension has its folder, opened, before any script. */
    @Test
    void aCreatedProjectWithVDSMLTHasItsMigrationFolderOpened(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("migration-vdsmlt"), true);

        assertTrue(Files.readString(project.resolve("src/main/java/module-info.java"))
                .contains("opens db.migration; // vidocq:migration-vdsmlt"));
        assertTrue(Files.isRegularFile(project.resolve("src/main/resources/db/migration/README.md")));
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    @Test
    void aProjectWithoutModuleInfoFailsAndGetsTheModuleItsPomNames(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of(), true);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        Files.delete(moduleInfo);

        Diagnostic directives = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.FAIL, directives.status());
        assertTrue(directives.fixable());

        String name = check(project).get("Main module").detail();
        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());
        // The project declares no MicroProfile Config implementation, and the fix adds Ravel's (#925).
        assertEquals("module " + name + " {\n"
                + "    requires io.vidocq.runtime.extensions.microprofile.ravel; // vidocq:config-ravel\n}\n",
                Files.readString(moduleInfo));
    }

    // -------------------------------------------------------------------------
    // Maven
    // -------------------------------------------------------------------------

    @Test
    void anOlderMavenThanThePinnedOneWarnsAndIsUpgraded(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of(), true);
        Path properties = project.resolve(".mvn/wrapper/maven-wrapper.properties");
        edit(properties, ProjectDoctor.PINNED_MAVEN_VERSION, "3.9.9");

        Diagnostic maven = check(project).get("Maven version");
        assertEquals(Diagnostic.Status.WARN, maven.status());
        assertTrue(maven.detail().contains("3.9.9"), maven.detail());
        assertTrue(maven.detail().contains(ProjectDoctor.PINNED_MAVEN_VERSION), maven.detail());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.readString(properties).contains("apache-maven-" + ProjectDoctor.PINNED_MAVEN_VERSION
                + "-bin.zip"), Files.readString(properties));
        assertEquals(Diagnostic.Status.OK, check(project).get("Maven version").status());
    }

    @Test
    void aNewerMavenIsFine(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of(), true);
        edit(project.resolve(".mvn/wrapper/maven-wrapper.properties"), ProjectDoctor.PINNED_MAVEN_VERSION, "3.10.0");

        assertEquals(Diagnostic.Status.OK, check(project).get("Maven version").status());
    }

    @Test
    void aMissingWrapperIsWritten(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of(), true);
        Files.delete(project.resolve("mvnw"));
        Files.delete(project.resolve("mvnw.cmd"));
        Files.delete(project.resolve(".mvn/wrapper/maven-wrapper.properties"));

        assertFalse(check(project).containsKey("Maven version"), "no wrapper, no version to compare");
        DoctorContext environment = DoctorFacts.gather(project, null, () -> DoctorFacts.Extensions.found(0));
        Diagnostic wrapper = byName(Diagnostics.run(environment)).get("Maven wrapper");
        assertEquals(Diagnostic.Status.WARN, wrapper.status());
        assertTrue(wrapper.fixable());

        ProjectDoctor.fix(project, RUNTIME, new RecordingReporter());

        assertTrue(Files.isExecutable(project.resolve("mvnw")));
        assertTrue(Files.isRegularFile(project.resolve(".mvn/wrapper/maven-wrapper.properties")));
    }

    @Test
    void mavenVersionsCompareByNumber() {
        assertTrue(ProjectDoctor.olderThan("3.9.9", "3.9.16"));
        assertFalse(ProjectDoctor.olderThan("3.9.16", "3.9.16"));
        assertFalse(ProjectDoctor.olderThan("4.0.0-rc-4", "3.9.16"));
        assertTrue(ProjectDoctor.olderThan("3.8", "3.9.16"));
    }

    // -------------------------------------------------------------------------
    // HTTP port
    // -------------------------------------------------------------------------

    @Test
    void aTakenHttpPortWarnsWithTheKeyThatMovesIt(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false);

        Diagnostic port = byName(ProjectDoctor.check(ProjectDoctor.read(project, p -> p != 8080))).get("HTTP port");

        assertEquals(Diagnostic.Status.WARN, port.status());
        assertTrue(port.detail().contains("8080"), port.detail());
        assertTrue(port.hint().contains("vidocq.http.port"), port.hint());
        assertFalse(port.fixable());
    }

    @Test
    void aBoundPortIsNotFree() throws IOException {
        try (var taken = new java.net.ServerSocket(0)) {
            assertFalse(DoctorFacts.portFree(taken.getLocalPort()));
        }
    }

    /** Another program on {@code 127.0.0.1} answers {@code localhost}, although the wildcard address can be bound. */
    @Test
    void aPortBoundOnTheLoopbackInterfaceIsNotFree() throws IOException {
        try (var taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.ofLiteral("127.0.0.1"))) {
            assertFalse(DoctorFacts.portFree(taken.getLocalPort()));
        }
    }

    /** A program that listens on the IPv4 addresses alone, as many do: macOS binds the IPv6 wildcard next to it. */
    @Test
    void aPortBoundOnEveryIpv4InterfaceIsNotFree() throws IOException {
        try (var taken = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.INET)) {
            taken.bind(new java.net.InetSocketAddress(0));
            assertFalse(DoctorFacts.portFree(taken.socket().getLocalPort()));
        }
    }

    /** The connection an application closed when it stopped stays in TIME_WAIT: the port is free (BUG-20261205-22). */
    @Test
    void thePortOfAnApplicationThatJustStoppedIsFree() throws IOException {
        int port;
        try (var server = new java.net.ServerSocket(0, 1, java.net.InetAddress.ofLiteral("127.0.0.1"));
                var client = new java.net.Socket(server.getInetAddress(), server.getLocalPort())) {
            port = server.getLocalPort();
            server.accept().close(); // the side that closes first keeps the connection in TIME_WAIT
            assertEquals(-1, client.getInputStream().read());
        }

        assertTrue(DoctorFacts.portFree(port));
    }

    @Test
    void theConfiguredPortIsTheOneChecked(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false);
        Path config = project.resolve("src/main/resources/vidocq.properties");
        edit(config, "vidocq.http.port=8080", "vidocq.http.port=9090");
        assertEquals(9090, ProjectDoctor.read(project, p -> true).httpPort());

        Files.writeString(config, Files.readString(config) + "vidocq.chappe.listener.default.port=9191\n");
        assertEquals(9191, ProjectDoctor.read(project, p -> true).httpPort(), "the explicit listener key wins");
    }

    // -------------------------------------------------------------------------
    // Fix
    // -------------------------------------------------------------------------

    @Test
    void aHealthyProjectNeedsNoFix(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("config-ravel", "rest-cassini"), false);
        String pom = Files.readString(project.resolve("pom.xml"));

        assertFalse(ProjectDoctor.fix(project, RUNTIME, new RecordingReporter()));
        assertEquals(pom, Files.readString(project.resolve("pom.xml")));
    }

    private static void removePath(Path pom, String artifactId) throws IOException {
        String text = Files.readString(pom);
        int at = text.indexOf("<artifactId>" + artifactId + "</artifactId>");
        int start = text.lastIndexOf("<path>", at);
        start = text.lastIndexOf('\n', start) + 1;
        int end = text.indexOf("</path>", at) + "</path>".length() + 1;
        Files.writeString(pom, text.substring(0, start) + text.substring(end));
    }

    private static void removeDependency(Path pom, String artifactId) throws IOException {
        String text = Files.readString(pom);
        int at = text.indexOf("<artifactId>" + artifactId + "</artifactId>");
        int start = text.lastIndexOf("<dependency>", at);
        start = text.lastIndexOf('\n', start) + 1;
        int end = text.indexOf("</dependency>", at) + "</dependency>".length() + 1;
        Files.writeString(pom, text.substring(0, start) + text.substring(end));
    }

    // -------------------------------------------------------------------------
    // Open module (an `open module` opens every package)
    // -------------------------------------------------------------------------

    @Test
    void anOpenModuleIsCreatedWithoutOpensAndPassesTheModuleCheck(@TempDir Path dir) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo",
                Set.of("rest-cassini", "migration-vdsmlt"), null, false, true), dir, RUNTIME, new RecordingReporter());
        Path project = dir.resolve("demo");
        String moduleInfo = Files.readString(project.resolve("src/main/java/module-info.java"));

        assertTrue(moduleInfo.contains("open module com.acme.demo {"), moduleInfo);
        assertFalse(moduleInfo.contains("opens "), moduleInfo);
        assertTrue(moduleInfo.contains("// vidocq:migration-vdsmlt"), moduleInfo);
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    @Test
    void anOpenModuleThatKeepsItsOpensLinesFailsAndFixLeavesOnlyRequires(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini"), false);
        Path moduleInfo = project.resolve("src/main/java/module-info.java");
        edit(moduleInfo, "module com.acme.demo {", "open module com.acme.demo {\n    opens com.acme.demo.legacy;");

        Diagnostic module = check(project).get("Module directives");
        assertEquals(Diagnostic.Status.FAIL, module.status());
        assertTrue(module.fixable());
        assertTrue(module.detail().contains("open module"), module.detail());

        var reporter = new RecordingReporter();
        assertTrue(ProjectDoctor.fix(project, RUNTIME, reporter));

        String fixed = Files.readString(moduleInfo);
        assertTrue(fixed.contains("open module com.acme.demo {"), fixed);
        assertFalse(fixed.contains("opens "), fixed);
        assertTrue(reporter.lines.stream().anyMatch(l -> l.contains("com.acme.demo.legacy")), reporter.lines.toString());
        assertEquals(Diagnostic.Status.OK, check(project).get("Module directives").status());
    }

    /** Mansart Data without the pool has no DataSource, unless the application produces its own: a warning. */
    @Test
    void mansartDataWithoutThePoolWarns(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini", "data-mansart"), false);
        ExtensionEditor.edit(project, List.of("pool-mansart"), false, RUNTIME, new RecordingReporter());

        Diagnostic required = check(project).get("Required extensions");

        assertEquals(Diagnostic.Status.WARN, required.status());
        assertTrue(required.detail().contains("data-mansart needs pool-mansart"), required.detail());
        assertFalse(required.fixable());
    }

    /**
     * Vidocq/vidocq#925: Health requires an implementation of MicroProfile Config, which the Config implementation check
     * reports, with its fix and the jars of the resolution counting; the required extensions say nothing more.
     */
    @Test
    void aMicroProfileExtensionWithoutConfigImplementationFailsTheConfigCheckOnly(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("rest-cassini", "health-knock"), false);

        Map<String, Diagnostic> checks = check(project);

        assertEquals(Diagnostic.Status.FAIL, checks.get("Config implementation").status());
        assertFalse(checks.containsKey("Required extensions"), String.valueOf(checks.get("Required extensions")));
    }

    @Test
    void aMicroProfileExtensionWithRavelHasNothingToSay(@TempDir Path dir) throws IOException {
        Path project = create(dir, Set.of("config-ravel", "rest-cassini", "health-knock"), false);

        Map<String, Diagnostic> checks = check(project);

        assertEquals(Diagnostic.Status.OK, checks.get("Config implementation").status());
        assertFalse(checks.containsKey("Required extensions"), String.valueOf(checks.get("Required extensions")));
    }

    @Test
    void mansartDataWithThePoolHasNothingToSay(@TempDir Path dir) throws IOException {
        // as vidocq create does: ProjectSpec.of brings the pool data-mansart requires
        ProjectScaffolder.scaffold(ProjectSpec.of("demo", "com.acme", "com.acme.demo",
                List.of("rest-cassini", "data-mansart"), null, false, "--package"), dir, RUNTIME, new RecordingReporter());
        Path project = dir.resolve("demo");

        Diagnostic required = check(project).get("Required extensions");
        assertNull(required, String.valueOf(required));
    }
}
