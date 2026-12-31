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

import io.vidocq.runtime.maven.frozen.Greeting;
import io.vidocq.runtime.maven.frozen.GreetingCreator;
import io.vidocq.runtime.maven.frozen.GreetingExtension;
import io.vidocq.runtime.maven.frozen.Hello;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.extensions.FrozenExtensions;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq:generate-tests} freezes the build compatible extensions over the deployment an in-process
 * {@code @VidocqTest} starts with, test output first, and writes the record in {@code target/test-classes}, where it
 * shadows the main record as the test indexes shadow the main ones.
 */
class VidocqGenerateTestsMojoTest {

    private static final String SERVICE =
            "META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension";

    @TempDir
    Path dir;

    private Path classes;
    private Path testClasses;

    private static final class RecordingLog extends SystemStreamLog {
        final List<String> infos = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        @Override
        public void info(CharSequence content) {
            infos.add(content.toString());
        }

        @Override
        public void warn(CharSequence content) {
            warnings.add(content.toString());
        }
    }

    /** A start's view: resources from its own path only, test output first. */
    private static final class TestLoader extends URLClassLoader {
        TestLoader(Path... path) throws IOException {
            super(urls(path), VidocqGenerateTestsMojoTest.class.getClassLoader());
        }

        private static URL[] urls(Path... path) throws IOException {
            URL[] urls = new URL[path.length];
            for (int i = 0; i < path.length; i++) {
                urls[i] = path[i].toUri().toURL();
            }
            return urls;
        }

        @Override
        public URL getResource(String name) {
            return findResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return findResources(name);
        }
    }

    /** The application has one bean; its test output brings an extension, as a test library or a test class would. */
    @BeforeEach
    void application() throws IOException {
        classes = Files.createDirectories(dir.resolve("target").resolve("classes"));
        write(classes, Hello.class);
        Files.createDirectories(classes.resolve("META-INF"));
        Files.writeString(classes.resolve("META-INF/vauban-beans.list"), Hello.class.getName() + "\n");
        testClasses = dir.resolve("target").resolve("test-classes");
        GreetingExtension.RUNS.set(0);
    }

    @Test
    void theTestRecordIsWrittenIntoTheTestOutput() throws Exception {
        for (Class<?> type : List.of(GreetingExtension.class, Greeting.class, GreetingCreator.class)) {
            write(testClasses, type);
        }
        Files.createDirectories(testClasses.resolve(SERVICE).getParent());
        Files.writeString(testClasses.resolve(SERVICE), GreetingExtension.class.getName() + "\n");
        // the test round's index holds the main lines too (vauban#101)
        Files.createDirectories(testClasses.resolve("META-INF"));
        Files.writeString(testClasses.resolve("META-INF/vauban-beans.list"), Hello.class.getName() + "\n");
        RecordingLog log = new RecordingLog();

        mojo(log, true).execute();

        assertTrue(Files.isRegularFile(testClasses.resolve(FrozenExtensions.PATH)), log.warnings.toString());
        assertFalse(Files.exists(classes.resolve(FrozenExtensions.PATH)), "the main record is not this goal's");
        GreetingExtension.RUNS.set(0);
        try (var loader = new TestLoader(testClasses, classes);
                VaubanContainer container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertEquals(0, GreetingExtension.RUNS.get(), "the start must not run the frozen extension");
            assertTrue(container.extensionsAtStart().frozen(), String.valueOf(container.extensionsAtStart().note()));
            assertEquals("hello from the build", container.select(Greeting.class).text());
        }
    }

    @Test
    void skipTestsLeavesTheTestOutputAlone() throws Exception {
        Files.createDirectories(testClasses.resolve("META-INF"));
        Files.writeString(testClasses.resolve("META-INF/vauban-beans.list"), Hello.class.getName() + "\n");
        VidocqGenerateTestsMojo mojo = mojo(new RecordingLog(), true);
        set(mojo, "skipTests", true);

        mojo.execute();

        assertFalse(Files.exists(testClasses.resolve(FrozenExtensions.PATH)), "no tests run: no record is needed");
    }

    @Test
    void noTestClassesNoRecord() throws Exception {
        RecordingLog log = new RecordingLog();

        mojo(log, true).execute();

        assertFalse(Files.exists(testClasses), "the goal creates no test output");
        assertTrue(log.warnings.isEmpty(), log.warnings.toString());
    }

    @Test
    void withoutTheParameterAnEarlierTestRecordGoes() throws Exception {
        Files.createDirectories(testClasses.resolve("META-INF"));
        Files.writeString(testClasses.resolve(FrozenExtensions.PATH), "fingerprint=old\n");

        mojo(new RecordingLog(), false).execute();

        assertFalse(Files.exists(testClasses.resolve(FrozenExtensions.PATH)));
    }

    private static void write(Path root, Class<?> type) throws IOException {
        Path file = root.resolve(type.getName().replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            Files.write(file, in.readAllBytes());
        }
    }

    private VidocqGenerateTestsMojo mojo(RecordingLog log, boolean freeze) throws Exception {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("app");
        model.setVersion("1.0");
        model.setBuild(new Build());
        MavenProject project = new MavenProject(model);
        project.setArtifacts(new LinkedHashSet<>());
        VidocqGenerateTestsMojo mojo = new VidocqGenerateTestsMojo();
        set(mojo, "project", project);
        set(mojo, "outputDirectory", classes.toFile());
        set(mojo, "testOutputDirectory", testClasses.toFile());
        set(mojo, "buildDirectory", classes.getParent().toFile());
        set(mojo, "freezeExtensions", freeze);
        mojo.setLog(log);
        return mojo;
    }

    private static void set(Object mojo, String field, Object value) throws Exception {
        Field f = mojo.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(mojo, value);
    }
}
