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
package io.vidocq.jakartaee.champollion.codegen.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The goal runs the annotation processor the plugin ships, and no class of the same name that a jar of the project's
 * compile classpath holds: the classpath is read for the types the triggers refer to, not for code to run.
 *
 * <p>Maven loads a plugin in a realm of its own, whose parent has none of its classes. The goal runs in a child JVM
 * that sets the same up: a minimal application class path, and the plugin, the processor and Maven in a class loader
 * below the platform loader. In one JVM with the whole test class path, the processor the goal names would be found
 * by the application loader first, whatever the project's classpath holds.</p>
 */
class GenerateMojoProcessorSourceTest {

    private static final class FixedClasspathProject extends MavenProject {
        private final List<String> classpath;

        FixedClasspathProject(List<String> classpath) {
            this.classpath = classpath;
        }

        @Override
        public List<String> getCompileClasspathElements() throws DependencyResolutionRequiredException {
            return classpath;
        }
    }

    /** Compiles a class named like the processor that records, when it is loaded, that it was. */
    private static Path lookAlikeProcessor(Path dir, Path marker) throws Exception {
        Path source = dir.resolve("src/io/vidocq/jakartaee/champollion/codegen/apt/JsonbStaticProcessor.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package io.vidocq.jakartaee.champollion.codegen.apt;
                public class JsonbStaticProcessor extends javax.annotation.processing.AbstractProcessor {
                    static {
                        try { java.nio.file.Files.writeString(java.nio.file.Path.of(%s), "loaded"); }
                        catch (java.io.IOException e) { throw new IllegalStateException(e); }
                    }
                    @Override public boolean process(java.util.Set<? extends javax.lang.model.element.TypeElement> a,
                                                     javax.annotation.processing.RoundEnvironment r) { return false; }
                    @Override public java.util.Set<String> getSupportedAnnotationTypes() { return java.util.Set.of("*"); }
                    @Override public javax.lang.model.SourceVersion getSupportedSourceVersion() {
                        return javax.lang.model.SourceVersion.latestSupported();
                    }
                }
                """.formatted('"' + marker.toString().replace("\\", "\\\\") + '"'));
        Path classes = dir.resolve("classes");
        Files.createDirectories(classes);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-d", classes.toString(), source.toString()),
                "the look-alike compiles");
        return classes;
    }

    /** Runs {@link #inRealm} in a child JVM; returns its exit code, and its output on failure. */
    private static String runInChild(Path lookAlike, Path out) throws Exception {
        Path testClasses = Path.of(GenerateMojoProcessorSourceTest.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process child = new ProcessBuilder(java.toString(), "-cp", testClasses.toString(),
                Launcher.class.getName(), System.getProperty("java.class.path"),
                lookAlike.toString(), out.toString())
                .redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes());
        return child.waitFor() == 0 ? "" : output;
    }

    /** Child JVM: the realm of the plugin, and the goal run in it. It refers to no Maven class itself. */
    public static final class Launcher {
        private Launcher() { }

        public static void main(String[] args) throws Exception {
            List<URL> urls = new ArrayList<>();
            for (String entry : args[0].split(File.pathSeparator)) urls.add(new File(entry).toURI().toURL());
            try (URLClassLoader realm = new URLClassLoader(urls.toArray(URL[]::new),
                    ClassLoader.getPlatformClassLoader())) {
                Class<?> type = Class.forName(GenerateMojoProcessorSourceTest.class.getName(), true, realm);
                Method run = type.getDeclaredMethod("inRealm", String.class, String.class, String.class);
                run.setAccessible(true);
                run.invoke(null, args[0], args[1], args[2]);
            }
        }
    }

    /** The goal, on a project whose classpath holds the look-alike first, then what the processor needs. */
    static void inRealm(String realmClasspath, String lookAlike, String out) throws Exception {
        List<String> classpath = new ArrayList<>();
        classpath.add(lookAlike);
        for (String entry : realmClasspath.split(File.pathSeparator)) {
            if (entry.contains("champollion-codegen-apt") || entry.contains("champollion-jsonb")
                    || entry.contains("champollion-jsonp") || entry.contains("champollion-api")
                    || entry.contains("jakarta.json")) {
                classpath.add(entry);
            }
        }
        GenerateMojo mojo = new GenerateMojo();
        mojo.setProject(new FixedClasspathProject(classpath));
        mojo.setTargets(List.of("com.example.Sample"));
        mojo.setOutputDirectory(new File(out));
        mojo.execute();
    }

    @Test
    void aProcessorOfTheClasspathIsNotRun(@TempDir Path tmp) throws Exception {
        Path marker = tmp.resolve("marker");
        Path lookAlike = lookAlikeProcessor(tmp, marker);
        Path out = tmp.resolve("gen");

        assertEquals("", runInChild(lookAlike, out), "the goal ran");

        assertFalse(Files.exists(marker), "code of the project's classpath ran in the build (marker written)");
        try (var files = Files.walk(out)) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().endsWith("$$Binding.java")),
                    "the processor the plugin ships generated the binding");
        }
    }
}
