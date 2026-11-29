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
package io.vidocq.buildinfo;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Properties;
import java.util.Set;

/**
 * Writes the build identity of a jar built with {@code io.vidocq:vidocq-parent},
 * {@code META-INF/vidocq/build-info/<artifactId>.properties}, which the startup banner reads, and sets its keys as
 * properties of the project: the release profile stamps the jar entries with {@code ${git.commit.time}}. The parent
 * binds it at {@code initialize}.
 *
 * <p>The keys are those {@code git-commit-id-maven-plugin} wrote before: {@code git.build.version},
 * {@code git.build.time}, {@code git.commit.id.abbrev}, {@code git.commit.time} and {@code git.dirty}. The commit is
 * read from {@code .git} as git reads it, through the {@code .git} file of a linked worktree ({@code gitdir:} and
 * {@code commondir}), where {@code git-commit-id-maven-plugin} named the main checkout's commit (Vidocq/vidocq#713).
 * The dirty flag and the commit time come from the {@code git} command, and are left out without its answer. Outside
 * any repository only the version and the build time are written, and the build goes on.</p>
 */
@Mojo(name = "build-info",
      defaultPhase = LifecyclePhase.INITIALIZE,
      requiresDependencyResolution = ResolutionScope.NONE,
      threadSafe = true)
public class BuildInfoMojo extends AbstractMojo {

    private static final String LOG_PREFIX = "Build identity: ";
    private static final String BUILD_TIME = "git.build.time";
    private static final String COMMIT = "git.commit.id.abbrev";
    /** The keys of the parent's identity, what {@code git-commit-id-maven-plugin} wrote for it. */
    private static final Set<String> KEYS = Set.of("git.build.version", BUILD_TIME, COMMIT, "git.commit.time",
            "git.dirty");

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    /** The file written. */
    @Parameter(defaultValue = "${project.build.outputDirectory}/META-INF/vidocq/build-info/${project.artifactId}.properties",
            required = true)
    File outputFile;

    /** Write nothing. */
    @Parameter(property = "vidocq.build-info.skip", defaultValue = "false")
    boolean skip;

    /** Write {@code git.build.time}; the release profile leaves it out, so that two builds of a commit are the same bytes. */
    @Parameter(defaultValue = "true")
    boolean buildTime;

    /**
     * Write {@code git.dirty}, from a {@code git status} of the working tree; CI leaves it out. Any value but
     * {@code true} reads as {@code false}, {@code ^none} too, the pattern CI gave {@code git-commit-id-maven-plugin}.
     */
    @Parameter(property = "vidocq.build-info.dirty", defaultValue = "true")
    boolean dirty;

    /** {@code project.build.outputTimestamp}: the build time when the pom sets one. */
    @Parameter(defaultValue = "${project.build.outputTimestamp}", readonly = true)
    String outputTimestamp;

    /** Tells whether the working tree is dirty: the {@code git} command on the PATH. */
    GitStatus status = GitStatus.command();

    /** Tells when the commit was made: the {@code git} command on the PATH. */
    GitCommitTime commitTime = GitCommitTime.command();

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info(LOG_PREFIX + "skipped (-Dvidocq.build-info.skip=true)");
            return;
        }
        if ("pom".equals(project.getPackaging())) {
            return;
        }
        Path basedir = project.getBasedir() == null ? Path.of("").toAbsolutePath() : project.getBasedir().toPath();
        BuildIdentity identity = BuildIdentity.collect(basedir, project.getVersion(),
                BuildIdentity.buildTime(outputTimestamp, Clock.systemUTC()), dirty ? status : GitStatus.NONE,
                commitTime);
        String content = identity.properties(key -> KEYS.contains(key)
                && (buildTime || !BUILD_TIME.equals(key))
                && !(identity.isUnversioned() && COMMIT.equals(key)));
        Path file = outputFile.toPath();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.ISO_8859_1);
            Properties written = new Properties();
            written.load(new StringReader(content));
            project.getProperties().putAll(written);
        } catch (IOException e) {
            throw new MojoExecutionException(LOG_PREFIX + "cannot write " + file, e);
        }
        getLog().info(LOG_PREFIX + identity.summary(dirty));
    }
}
