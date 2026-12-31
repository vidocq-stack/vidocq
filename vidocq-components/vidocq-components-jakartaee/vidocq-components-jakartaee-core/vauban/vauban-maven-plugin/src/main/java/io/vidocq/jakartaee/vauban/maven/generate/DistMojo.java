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
package io.vidocq.jakartaee.vauban.maven.generate;

import io.vidocq.jakartaee.vauban.sjar.SjarHeader;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.MavenProjectHelper;

import java.io.File;
import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Maven goal that packages the application as a distribution ZIP containing
 * launch scripts and all dependency JARs.
 *
 * <p>Produces:
 * <pre>
 * target/myapp-1.0-dist.zip
 *   myapp-1.0/
 *     bin/run.sh    — Unix launch script
 *     bin/run.cmd   — Windows launch script
 *     lib/*.jar     — application JAR + all dependencies
 * </pre>
 *
 * <p>The scripts launch the application on the class path. When {@code vauban:encrypt} ran before this goal, they
 * launch it on the module path through {@code io.vidocq.jakartaee.vauban.classloader.Launch}: only the Vauban class loader reads
 * encrypted classes.
 *
 * <p>The ZIP is attached as a Maven artifact (classifier=dist, type=zip).
 */
@Mojo(name = "dist",
      defaultPhase = LifecyclePhase.PACKAGE,
      requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
      threadSafe = true)
public class DistMojo extends AbstractMojo {

    /** The module and the class that run an application in a Vauban layer. */
    private static final String LAUNCHER = "io.vidocq.jakartaee.vauban.classloader/io.vidocq.jakartaee.vauban.classloader.Launch";

    /** A parameter and a requirement of the hand-written descriptor: {@code @Component} says the second. */
    @SuppressWarnings("java:S1874") // deprecated for @Inject, whose runtime retention could change the injection
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    @Component
    private MavenProject project;

    /**
     * Attaches the distribution ZIP to the project. Injected by the {@code requirement} the hand-written
     * {@code META-INF/maven/plugin.xml} declares for this goal (no descriptor is generated from annotations);
     * {@code @Component} has class retention and says the same, for the descriptor's check.
     */
    @SuppressWarnings("java:S1874") // deprecated for @Inject, whose runtime retention could change the injection
    @Component
    private MavenProjectHelper projectHelper;

    /**
     * Fully qualified main class name.
     */
    @Parameter(property = "vauban.dist.mainClass", required = true)
    private String mainClass;

    /**
     * Root directory name inside the ZIP (default: artifactId-version).
     */
    @Parameter(property = "vauban.dist.name")
    private String distName;

    /**
     * Name of the launch scripts (default: "run").
     */
    @Parameter(property = "vauban.dist.scriptName", defaultValue = "run")
    private String scriptName;

    /**
     * Additional JVM arguments for the launch scripts.
     */
    @Parameter(property = "vauban.dist.jvmArgs", defaultValue = "")
    private String jvmArgs;

    /**
     * Whether to skip distribution packaging.
     */
    @Parameter(property = "vauban.dist.skip", defaultValue = "false")
    private boolean skip;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File buildDirectory;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("Vauban: distribution packaging skipped");
            return;
        }

        var artifact = project.getArtifact();
        if (artifact == null || artifact.getFile() == null) {
            throw new MojoExecutionException(
                    "No project artifact. The dist goal must run after the package phase.");
        }

        if (distName == null || distName.isBlank()) {
            distName = project.getArtifactId() + "-" + project.getVersion();
        }

        try {
            var distDir = buildDirectory.toPath().resolve(distName);
            var libDir = distDir.resolve("lib");
            var binDir = distDir.resolve("bin");
            Files.createDirectories(libDir);
            Files.createDirectories(binDir);

            // 1. Copy project JAR
            var projectJar = artifact.getFile().toPath();
            Files.copy(projectJar, libDir.resolve(projectJar.getFileName()),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            // 2. Copy all dependency JARs
            int depCount = 0;
            for (var dep : project.getArtifacts()) {
                var depFile = dep.getFile();
                if (depFile != null && depFile.exists()) {
                    var targetName = depFile.getName();
                    if (depFile.isDirectory()) {
                        // Reactor dependency (target/classes) — skip, it's already in the project JAR
                        continue;
                    }
                    Files.copy(depFile.toPath(), libDir.resolve(targetName),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    depCount++;
                }
            }

            // 3. Generate launch scripts
            var jvmArgsStr = (jvmArgs != null && !jvmArgs.isBlank()) ? jvmArgs + " " : "";
            var encryptedModule = encryptedModule(projectJar);
            writeShScript(binDir.resolve(scriptName + ".sh"),
                    jvmArgsStr + target(encryptedModule, "\"$APP_HOME/lib", "/"));
            writeCmdScript(binDir.resolve(scriptName + ".cmd"),
                    jvmArgsStr + target(encryptedModule, "\"%APP_HOME%\\lib", "\\"));

            // 4. Create ZIP
            var zipName = project.getArtifactId() + "-" + project.getVersion() + "-dist.zip";
            var zipPath = buildDirectory.toPath().resolve(zipName);
            createZip(distDir, zipPath);

            // 5. Attach as Maven artifact
            projectHelper.attachArtifact(project, "zip", "dist", zipPath.toFile());

            getLog().info("Vauban: distribution created — " + zipName
                    + " (" + (depCount + 1) + " JARs, scripts: " + scriptName + ".sh/.cmd)");

        } catch (IOException e) {
            throw new MojoExecutionException("Distribution packaging failed", e);
        }
    }

    /**
     * The module of the application when {@code vauban:encrypt} encrypted its jar, which it does to modular jars only;
     * empty otherwise.
     */
    private static Optional<String> encryptedModule(Path projectJar) throws IOException {
        try (var jar = new JarFile(projectJar.toFile())) {
            if (jar.getEntry(SjarHeader.HEADER_ENTRY) == null) {
                return Optional.empty();
            }
            try (var moduleInfo = jar.getInputStream(jar.getEntry("module-info.class"))) {
                return Optional.of(ModuleDescriptor.read(moduleInfo).name());
            }
        }
    }

    /**
     * What the {@code java} command runs: the main class on the class path or, for an encrypted application, in the
     * Vauban layer. The class loader of the JVM finds no encrypted class (BUG-20261204-84).
     *
     * @param lib the library directory of the distribution, with its opening quote
     */
    private String target(Optional<String> encryptedModule, String lib, String separator) {
        return encryptedModule
                .map(module -> "-p " + lib + "\" --add-modules ALL-MODULE-PATH -m " + LAUNCHER + " " + module + "/")
                .orElseGet(() -> "-cp " + lib + separator + "*\" ") + mainClass;
    }

    private void writeShScript(Path path, String command) throws IOException {
        var script = """
                #!/bin/bash
                SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
                APP_HOME="$(dirname "$SCRIPT_DIR")"
                exec java $JAVA_OPTS %s "$@"
                """.formatted(command);
        Files.writeString(path, script, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(path, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE));
        } catch (UnsupportedOperationException _) {
            // Windows — no POSIX permissions
        }
    }

    private void writeCmdScript(Path path, String command) throws IOException {
        var script = """
                @echo off
                set APP_HOME=%%~dp0..
                java %%JAVA_OPTS%% %s %%*
                """.formatted(command);
        Files.writeString(path, script, StandardCharsets.UTF_8);
    }

    private void createZip(Path sourceDir, Path zipPath) throws IOException {
        var baseName = sourceDir.getFileName().toString();
        try (var zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            Files.walkFileTree(sourceDir, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file,
                        java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    var entryName = baseName + "/" + sourceDir.relativize(file).toString();
                    zos.putNextEntry(new ZipEntry(entryName));
                    Files.copy(file, zos);
                    zos.closeEntry();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        }
    }
}
