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

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.lang.module.InvalidModuleDescriptorException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Declares in the compiled {@code module-info.class} the providers the project's {@code META-INF/services} files list
 * for its own classes, the ones the annotation processors generate ({@link ApplicationProvides}): a named module on
 * the module path, as in a test or an IDE launch, is asked for its providers through its descriptor only.
 *
 * <p>Light on purpose: it reads the output directory and rewrites one file, so Eclipse's Maven integration (m2e:
 * Eclipse, VS Code's Java extension) runs it after each incremental build, where it ignores {@code generate}. Bound
 * to {@code process-classes} by {@code vidocq-runtime-parent}. It reads the compile dependencies to leave out a
 * service the module does not read (BUG-20270101-52).</p>
 */
@Mojo(name = "module-provides",
      defaultPhase = LifecyclePhase.PROCESS_CLASSES,
      requiresDependencyResolution = ResolutionScope.COMPILE,
      threadSafe = true)
public class VidocqModuleProvidesMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    File outputDirectory;

    @Parameter(property = "vidocq.moduleProvides.skip", defaultValue = "false")
    boolean skip;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip || PomProject.skipped(project, "module-provides", getLog())) {
            return;
        }
        List<String> added;
        try {
            added = ApplicationProvides.declare(outputDirectory.toPath(), modulePath(), getLog()::warn);
        } catch (IOException | IllegalArgumentException | InvalidModuleDescriptorException e) {
            throw new MojoExecutionException("Vidocq module-provides: could not complete "
                    + outputDirectory.toPath().resolve(ApplicationProvides.DESCRIPTOR), e);
        }
        if (!added.isEmpty()) {
            getLog().info("Vidocq module-provides: declared in " + ApplicationProvides.DESCRIPTOR + " the "
                    + added.size() + " service(s) " + ApplicationProvides.SERVICES + " lists for the module's own"
                    + " classes: " + String.join("; ", added));
        }
    }

    /** The jars and directories the project compiles against: where the services it provides are exported. */
    private List<Path> modulePath() {
        List<Path> paths = new ArrayList<>();
        for (Artifact artifact : project.getArtifacts()) {
            File file = artifact.getFile();
            if (file != null && (file.isDirectory() || file.getName().endsWith(".jar"))) {
                paths.add(file.toPath());
            }
        }
        return paths;
    }
}
