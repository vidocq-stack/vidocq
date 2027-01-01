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

import io.vidocq.runtime.tooling.DoctorContext;
import io.vidocq.runtime.tooling.DoctorFacts;
import io.vidocq.runtime.tooling.DoctorReport;
import io.vidocq.runtime.tooling.KnownExtensions;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code vidocq:doctor} and {@code vidocq:list-extensions}, the reports of {@code vidocq doctor} and {@code vidocq extension list} (Vidocq/vidocq#314). */
class VidocqProjectReportMojoTest {

    private static final String CASSINI_GROUP = "io.vidocq.runtime.extensions.jakartaee";
    private static final String CASSINI = "vidocq-runtime-cassini-rest-extension";

    @TempDir
    Path dir;

    private final List<String> lines = new ArrayList<>();

    @Test
    void listExtensionsShowsTheInstalledOnesTransitiveOnesMarked() throws Exception {
        MavenProject project = project();

        mojo(new VidocqListExtensionsMojo(), project).execute();

        assertEquals("info: Installed extensions:", lines.getFirst());
        assertTrue(lines.contains("info:   ✔ rest-cassini               " + CASSINI_GROUP + ":" + CASSINI + ":0.4.0"),
                lines.toString());
        assertTrue(lines.contains("info:   ✔ webserver-chappe           io.vidocq.runtime.extensions.essentials:"
                + "vidocq-runtime-chappe-webserver-extension:0.4.0  (transitive)"), lines.toString());
        assertTrue(lines.contains("info:   ✔ config-ravel               io.vidocq.runtime.extensions.microprofile:"
                + "vidocq-runtime-ravel-config-extension:0.4.0  (transitive)"), lines.toString());
        assertEquals(4, lines.size(), "the core jar is no extension: " + lines);
    }

    @Test
    void listExtensionsAddsTheCatalogOnRequest() throws Exception {
        VidocqListExtensionsMojo mojo = mojo(new VidocqListExtensionsMojo(), project());
        set(mojo, "available", true);

        mojo.execute();

        assertTrue(lines.contains("info: Available extensions:"), lines.toString());
        assertEquals(KnownExtensions.catalog().size(),
                lines.stream().filter(l -> l.startsWith("info:     • ")).count(), lines.toString());
        // By family, as vidocq extension list --available (Vidocq/vidocq#353).
        assertEquals(List.of("info:   Jakarta EE", "info:   MicroProfile", "info:   Data", "info:   Web"),
                lines.stream().filter(l -> l.matches("info:   [A-Z][\\w ]+")).toList(), lines.toString());
        assertTrue(lines.getLast().contains("mvn vidocq:add-extension -Dextensions=<id>"), lines.getLast());
    }

    @Test
    void listExtensionsSaysHowToAddOneWhenThereIsNone() throws Exception {
        MavenProject project = new MavenProject(new Model());
        project.setArtifacts(Set.of());

        mojo(new VidocqListExtensionsMojo(), project).execute();

        assertEquals(List.of("info: Installed extensions:",
                "info:   (none — add one with mvn vidocq:add-extension -Dextensions=<id>)"), lines);
    }

    @Test
    void doctorCountsTheExtensionsOfTheProject() throws Exception {
        MavenProject project = project();
        startable();
        project.setFile(dir.resolve("pom.xml").toFile());

        mojo(new VidocqDoctorMojo(), project).execute();

        assertTrue(lines.stream().anyMatch(l -> l.matches("info: ✔ Extensions +3 extensions in the runtime dependencies")),
                lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("info: ✔ Vidocq project ")), lines.toString());
        assertTrue(lines.getLast().matches("info:   \\d+ checks — \\d+ ok, \\d+ warning\\(s\\), 0 failed"), lines.getLast());
    }

    /** {@code -Dvidocq.doctor.fix} repairs the project first, as {@code vidocq doctor --fix} does (#339). */
    @Test
    void doctorFixRepairsTheProjectFirst() throws Exception {
        MavenProject project = project();
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                    <parent>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-parent</artifactId>
                        <version>0.4.0</version>
                    </parent>
                    <artifactId>demo</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>%s</groupId>
                            <artifactId>%s</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(CASSINI_GROUP, CASSINI));
        Path moduleInfo = Files.createDirectories(dir.resolve("src/main/java")).resolve("module-info.java");
        Files.writeString(moduleInfo, "module com.acme.demo {\n}\n");
        VidocqDoctorMojo mojo = mojo(new VidocqDoctorMojo(), project);
        set(mojo, "fix", true);
        set(mojo, "runtimeVersion", "0.4.0");

        mojo.execute();

        assertTrue(Files.readString(moduleInfo).contains("requires io.vidocq.runtime.extensions.jakartaee.cassini; // vidocq:rest-cassini"),
                Files.readString(moduleInfo));
        assertTrue(Files.isRegularFile(dir.resolve("mvnw")), "the missing wrapper is written");
        assertTrue(lines.stream().anyMatch(l -> l.matches("info: ✔ Module directives +module-info.java declares.*")),
                lines.toString());
    }

    @Test
    void aFixableCheckNamesTheGoalThatFixesIt() throws Exception {
        MavenProject project = project();
        startable();
        Path pom = dir.resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace("    <build>\n", """
                    <dependencies>
                        <dependency>
                            <groupId>%s</groupId>
                            <artifactId>%s</artifactId>
                        </dependency>
                    </dependencies>
                    <build>
                """.formatted(CASSINI_GROUP, CASSINI)));

        // The module of rest-cassini is not required: a warning since BUG-20270101-58, javac asks for it when used.
        mojo(new VidocqDoctorMojo(), project).execute();

        assertTrue(lines.contains("warn:     ↳ Fix: mvn vidocq:doctor -Dvidocq.doctor.fix"), lines.toString());
    }

    /** The diagnosis of {@code vidocq doctor}, line for line, without the CLI's colours (Vidocq/vidocq#779). */
    @Test
    void doctorPrintsTheLinesOfTheSharedReport() throws Exception {
        MavenProject project = project();
        startable();
        VidocqDoctorMojo mojo = mojo(new VidocqDoctorMojo(), project);
        set(mojo, "verbose", true);

        mojo.execute();

        DoctorReport report = DoctorReport.of(dir, System.getenv("JAVA_HOME"),
                () -> DoctorFacts.Extensions.found(3, List.of(), true, true));
        List<String> expected = report.diagnostics().stream().map(DoctorReport::line).toList();
        List<String> printed = lines.stream().map(l -> l.substring(l.indexOf(": ") + 2))
                .filter(l -> !l.startsWith(" ")).toList();
        assertEquals(expected, printed.subList(0, expected.size()));
        assertTrue(lines.contains("info:   " + report.verdict()), lines.toString());
        assertTrue(lines.contains("info:   Minimum Java: 25"), lines.toString());
    }

    @Test
    void aFailedCheckFailsTheBuild() throws Exception {
        MavenProject project = project();
        VidocqDoctorMojo mojo = new VidocqDoctorMojo() {
            @Override
            DoctorContext context() {
                return new DoctorContext(21, "21.0.5", 25, null, false, true, true, true, 1);
            }
        };

        MojoFailureException failure = assertThrows(MojoFailureException.class, () -> mojo(mojo, project).execute());

        assertTrue(failure.getMessage().contains("vidocq:doctor"), failure.getMessage());
        assertTrue(failure.getMessage().contains("One or more checks failed"), failure.getMessage());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("error: ✘ Java version ")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("error:     ↳ Install a JDK 25+")), lines.toString());
    }

    /** The descriptions of the configuration keys the project's jars ship are checked, as a warning. */
    @Test
    void doctorWarnsOfAValueThatIsNotOfTheTypeOfItsKeyAndDoesNotFail() throws Exception {
        MavenProject project = describedProject("vidocq.sample.port=eighty\n");

        mojo(new VidocqDoctorMojo(), project).execute();

        assertTrue(lines.contains("warn: ⚠ Config values     vidocq.sample.port=eighty — is not an int"),
                lines.toString());
        assertTrue(lines.contains("info: ✔ Key descriptions  1 file, 1 key described"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("warn:     ↳ ") && l.endsWith(
                "sample.jar!/META-INF/vidocq/config-user-keys.properties:2")), lines.toString());
        assertTrue(lines.getLast().matches("info:   \\d+ checks — \\d+ ok, \\d+ warning\\(s\\), 0 failed"),
                lines.getLast());
    }

    @Test
    void doctorSaysThatTheValuesOfTheDescribedKeysFit() throws Exception {
        MavenProject project = describedProject("vidocq.sample.port=80\n");

        mojo(new VidocqDoctorMojo(), project).execute();

        assertTrue(lines.contains("info: ✔ Config values     1 described key, every value fits"), lines.toString());
        assertTrue(lines.stream().noneMatch(l -> l.startsWith("warn: ⚠ Config values")), lines.toString());
    }

    /** A dependency whose jar is damaged: the goal names the jar, and the CLI prints the same line. */
    @Test
    void doctorWarnsOfAJarThatCannotBeOpened() throws Exception {
        MavenProject project = describedProject("vidocq.sample.port=80\n");
        Path bad = Files.writeString(dir.resolve("bad-1.0.jar"), "PK truncated");
        Set<Artifact> artifacts = new LinkedHashSet<>(project.getArtifacts());
        artifacts.add(artifact("com.acme", "bad", bad));
        project.setArtifacts(artifacts);

        mojo(new VidocqDoctorMojo(), project).execute();

        assertTrue(lines.stream().anyMatch(l -> l.startsWith(
                "warn: ⚠ Key descriptions  " + bad + " — cannot be read as a jar")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("warn:     ↳ ") && l.contains("damaged")),
                lines.toString());
        assertTrue(lines.contains("info: ✔ Config values     1 described key, every value fits"), lines.toString());
    }

    /** The two checks come last, after those of the project, and a project whose jars describe nothing passes. */
    @Test
    void doctorChecksTheKeyDescriptionsAfterTheProject() throws Exception {
        MavenProject project = project();
        startable();

        mojo(new VidocqDoctorMojo(), project).execute();

        assertEquals(List.of("info: ✔ Key descriptions  no jar of the project describes its configuration keys",
                        "info: ✔ Config values     no described key in vidocq.properties"),
                lines.subList(lines.size() - 4, lines.size() - 2), lines.toString());
        assertEquals("info:   No blocking issues found.", lines.get(lines.size() - 2), lines.toString());
    }

    /**
     * An application that has what it needs to start, the runtime through its extension: only the artifacts Maven
     * resolved tell that it is there (Vidocq/vidocq#938).
     */
    private void startable() throws IOException {
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                    <parent>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-parent</artifactId>
                        <version>0.4.0</version>
                    </parent>
                    <artifactId>demo</artifactId>
                    <properties>
                        <vidocq.mainModule>com.acme.demo</vidocq.mainModule>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>io.vidocq.runtime</groupId>
                                <artifactId>vidocq-runtime-maven-plugin</artifactId>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);
        Files.writeString(Files.createDirectories(dir.resolve("src/main/java")).resolve("module-info.java"),
                "module com.acme.demo {\n}\n");
    }

    /** Vidocq/vidocq#938: the runtime is neither declared nor brought by an extension. */
    @Test
    void doctorFailsWithoutTheRuntimeOnTheClassPath() throws Exception {
        MavenProject project = project();
        startable();
        project.setArtifacts(project.getArtifacts().stream()
                .filter(a -> !a.getArtifactId().equals("vidocq-runtime-core")).collect(Collectors.toSet()));

        assertThrows(MojoFailureException.class, () -> mojo(new VidocqDoctorMojo(), project).execute());

        assertTrue(lines.contains("error: ✘ Runtime core      vidocq-runtime-core is not in the runtime dependencies"),
                lines.toString());
    }

    /** The prefix {@code vidocq:} resolves through the plugin of the pom: without it, the fix has its full name. */
    @Test
    void theFixOfAProjectWithoutThePluginHasItsFullName() throws Exception {
        MavenProject project = project();
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                <groupId>io.vidocq.runtime.acme</groupId>
                <artifactId>plain</artifactId>
                </project>
                """);
        VidocqDoctorMojo mojo = mojo(new VidocqDoctorMojo(), project);
        set(mojo, "runtimeVersion", "1.2.3");

        assertThrows(MojoFailureException.class, mojo::execute);

        assertTrue(lines.contains("error:     ↳ Fix: mvn io.vidocq.runtime:vidocq-runtime-maven-plugin:1.2.3:doctor"
                + " -Dvidocq.doctor.fix"), lines.toString());
    }

    /** The project of {@link #project()}, one of whose jars describes a key, with this {@code vidocq.properties}. */
    private MavenProject describedProject(String config) throws IOException {
        MavenProject project = project();
        startable();
        Path resources = Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(resources.resolve("vidocq.properties"), config);
        Path jar = dir.resolve("sample.jar");
        try (OutputStream out = Files.newOutputStream(jar); var zip = new JarOutputStream(out)) {
            zip.putNextEntry(new JarEntry("META-INF/vidocq/config-user-keys.properties"));
            zip.write("format=1\nvidocq.sample.port|type=int\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Set<Artifact> artifacts = new LinkedHashSet<>(project.getArtifacts());
        artifacts.add(artifact("com.acme", "sample", jar));
        Artifact unresolved = artifact("com.acme", "unresolved", jar);
        unresolved.setFile(null);
        artifacts.add(unresolved);
        project.setArtifacts(artifacts);
        return project;
    }

    /**
     * A project declaring Cassini, which brings Chappe, and that resolves config-ravel, the MicroProfile Config
     * implementation the runtime needs (#925); the core jar provides no extension.
     */
    private MavenProject project() throws IOException {
        Model model = new Model();
        Dependency cassini = new Dependency();
        cassini.setGroupId(CASSINI_GROUP);
        cassini.setArtifactId(CASSINI);
        model.addDependency(cassini);
        MavenProject project = new MavenProject(model);
        project.setFile(dir.resolve("pom.xml").toFile());
        Set<Artifact> artifacts = new LinkedHashSet<>();
        artifacts.add(artifact("io.vidocq.runtime", "vidocq-runtime-core", jar("core.jar", false)));
        artifacts.add(artifact(CASSINI_GROUP, CASSINI, jar("cassini.jar", true)));
        artifacts.add(artifact("io.vidocq.runtime.extensions.essentials", "vidocq-runtime-chappe-webserver-extension",
                jar("chappe.jar", true)));
        artifacts.add(artifact("io.vidocq.runtime.extensions.microprofile", "vidocq-runtime-ravel-config-extension",
                configImplementation(jar("ravel.jar", true))));
        project.setArtifacts(artifacts);
        return project;
    }

    /** {@code jar} with the descriptor of an extension that implements MicroProfile Config. */
    private static Path configImplementation(Path jar) throws IOException {
        try (var zip = java.nio.file.FileSystems.newFileSystem(jar)) {
            Path descriptor = zip.getPath("META-INF/vidocq/extension.properties");
            Files.createDirectories(descriptor.getParent());
            Files.writeString(descriptor, "id = config-ravel\nimplements = microprofile-config\n");
        }
        return jar;
    }

    private static Artifact artifact(String groupId, String artifactId, Path file) {
        Artifact artifact = new DefaultArtifact(groupId, artifactId, "0.4.0", "compile", "jar", null,
                new DefaultArtifactHandler("jar"));
        artifact.setFile(file.toFile());
        return artifact;
    }

    /** An automatic-module jar; {@code extension} gives it the service file of an extension. */
    private Path jar(String name, boolean extension) throws IOException {
        Path jar = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(jar); var zip = new JarOutputStream(out)) {
            if (extension) {
                zip.putNextEntry(new JarEntry("META-INF/services/io.vidocq.runtime.spi.VidocqExtension"));
                zip.write("x.y.Ext\n".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.putNextEntry(new JarEntry("x/y/Ext.class"));
            zip.closeEntry();
        }
        return jar;
    }

    private <M extends org.apache.maven.plugin.AbstractMojo> M mojo(M mojo, MavenProject project) throws Exception {
        set(mojo, "project", project);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                lines.add("info: " + content);
            }

            @Override
            public void warn(CharSequence content) {
                lines.add("warn: " + content);
            }

            @Override
            public void error(CharSequence content) {
                lines.add("error: " + content);
            }
        });
        return mojo;
    }

    /** Sets the field {@code name} of {@code target}, declared by its class or a superclass. */
    private static void set(Object target, String name, Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException _) {
                // declared higher up
            }
        }
        throw new NoSuchFieldException(name);
    }
}
