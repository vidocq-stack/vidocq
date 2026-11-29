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

import org.apache.maven.model.Model;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Vidocq/vidocq#713: the build identity of a jar built with {@code io.vidocq:vidocq-parent},
 * {@code META-INF/vidocq/build-info/<artifactId>.properties}. {@code git-commit-id-maven-plugin}, which wrote it
 * before, named the main checkout's commit in a linked worktree ({@code git worktree add}), with that commit's time and
 * the main checkout's dirty flag; the goal reads {@code .git} as git does, through the worktree's {@code gitdir:} and
 * {@code commondir}.
 */
class BuildInfoMojoTest {

    private static final String ABBREV = "git.commit.id.abbrev";
    private static final String COMMIT_TIME = "git.commit.time";
    private static final String BUILD_TIME = "git.build.time";
    private static final String DIRTY = "git.dirty";
    private static final String COMMIT = "9beafc47e1c8685e0123456789abcdef01234567";

    @TempDir
    Path dir;

    /** A real worktree, built by the {@code git} command: the goal names the worktree's commit, its time and state. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLinkedWorktreeNamesItsOwnCommit() throws Exception {
        assumeTrue(git(dir, "--version") != null, "no git command on this machine");
        Path main = Files.createDirectories(dir.resolve("main"));
        git(main, "init", "-q", "-b", "main");
        Files.writeString(main.resolve("README"), "main\n");
        git(main, "add", "README");
        commit(main, "first", "2026-11-01T10:00:00Z");
        Path worktree = dir.resolve("worktree");
        git(main, "worktree", "add", "-q", "-b", "ahead", worktree.toString());
        Files.writeString(worktree.resolve("README"), "ahead\n");
        git(worktree, "add", "README");
        commit(worktree, "second", "2026-11-02T11:00:00Z");
        // The main checkout is dirty, the worktree is clean: the flag must be the worktree's.
        Files.writeString(main.resolve("README"), "changed in the main checkout\n");
        String worktreeHead = git(worktree, "rev-parse", "HEAD").strip();
        Path module = Files.createDirectories(worktree.resolve("module"));

        BuildInfoMojo mojo = mojo(project(module, "jar"));
        mojo.execute();

        Properties written = written(module);
        assertEquals(worktreeHead.substring(0, 8), written.getProperty(ABBREV), written.toString());
        assertEquals("2026-11-02T11:00:00Z", written.getProperty(COMMIT_TIME));
        assertEquals("false", written.getProperty(DIRTY));
        assertEquals("2026-11-02T11:00:00Z", mojo.project.getProperties().getProperty(COMMIT_TIME),
                "the release profile stamps the jar entries with ${git.commit.time}");
    }

    /** The keys {@code git-commit-id-maven-plugin} wrote for the parent, and those alone. */
    @Test
    void theParentWritesItsOwnKeySet() throws Exception {
        repository(dir);
        BuildInfoMojo mojo = mojo(project(dir, "jar"));
        mojo.status = d -> Optional.of(true);
        mojo.commitTime = (d, commit) -> Optional.of(Instant.parse("2026-11-06T09:30:00Z"));

        mojo.execute();

        Properties written = written(dir);
        assertEquals(Set.of("git.build.version", BUILD_TIME, ABBREV, COMMIT_TIME, DIRTY), written.stringPropertyNames());
        assertEquals("1.0.0-SNAPSHOT", written.getProperty("git.build.version"));
        assertEquals("9beafc47", written.getProperty(ABBREV));
        assertEquals("true", written.getProperty(DIRTY));
        for (String key : written.stringPropertyNames()) {
            assertEquals(written.getProperty(key), mojo.project.getProperties().getProperty(key), key);
        }
    }

    /**
     * The release profile leaves the build time out, so that two builds of a commit are the same bytes; CI leaves the
     * dirty flag out ({@code -Dvidocq.build-info.dirty=^none} or {@code false}): git is not asked then.
     */
    @Test
    void theBuildTimeAndTheDirtyFlagCanBeLeftOut() throws Exception {
        repository(dir);
        BuildInfoMojo mojo = mojo(project(dir, "jar"));
        mojo.buildTime = false;
        mojo.dirty = false;
        mojo.status = d -> {
            throw new AssertionError("git status is not asked when the flag is left out");
        };
        mojo.commitTime = (d, commit) -> Optional.of(Instant.parse("2026-11-06T09:30:00Z"));

        mojo.execute();

        Properties written = written(dir);
        assertEquals(Set.of("git.build.version", ABBREV, COMMIT_TIME), written.stringPropertyNames());
    }

    /** A source archive, outside any repository: the version and the build time, as before. */
    @Test
    void withoutARepositoryOnlyTheVersionAndTheBuildTime() throws Exception {
        BuildInfoMojo mojo = mojo(project(dir, "jar"));

        mojo.execute();

        assertEquals(Set.of("git.build.version", BUILD_TIME), written(dir).stringPropertyNames());
    }

    @Test
    void aPomModuleAndASkipWriteNothing() throws Exception {
        repository(dir);
        mojo(project(dir, "pom")).execute();
        BuildInfoMojo skipped = mojo(project(dir, "jar"));
        skipped.skip = true;
        skipped.execute();

        assertFalse(Files.exists(dir.resolve("target/classes/META-INF")), "nothing is written");
        assertNull(skipped.project.getProperties().getProperty(ABBREV));
    }

    private BuildInfoMojo mojo(MavenProject project) {
        BuildInfoMojo mojo = new BuildInfoMojo();
        mojo.project = project;
        mojo.outputFile = project.getBasedir().toPath()
                .resolve("target/classes/META-INF/vidocq/build-info/todo.properties").toFile();
        mojo.buildTime = true;
        mojo.dirty = true;
        mojo.status = GitStatus.command();
        mojo.commitTime = GitCommitTime.command();
        return mojo;
    }

    private static MavenProject project(Path basedir, String packaging) {
        Model model = new Model();
        model.setGroupId("com.acme");
        model.setArtifactId("todo");
        model.setVersion("1.0.0-SNAPSHOT");
        model.setPackaging(packaging);
        MavenProject project = new MavenProject(model);
        project.setFile(basedir.resolve("pom.xml").toFile());
        return project;
    }

    private static Properties written(Path basedir) throws IOException {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(
                basedir.resolve("target/classes/META-INF/vidocq/build-info/todo.properties"), StandardCharsets.ISO_8859_1)) {
            properties.load(in);
        }
        return properties;
    }

    private static void repository(Path root) throws IOException {
        Files.createDirectories(root.resolve(".git/refs/heads"));
        Files.writeString(root.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        Files.writeString(root.resolve(".git/refs/heads/main"), COMMIT + "\n");
    }

    private static void commit(Path tree, String message, String date) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", tree.toString(), "-c", "user.name=Test",
                "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", "commit", "-q", "-m", message));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_AUTHOR_DATE", date);
        builder.environment().put("GIT_COMMITTER_DATE", date);
        run(builder);
    }

    /** What {@code git} printed, or {@code null} when it is missing or failed. */
    private static String git(Path tree, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", tree.toString()));
        command.addAll(List.of(arguments));
        return run(new ProcessBuilder(command).redirectErrorStream(true));
    }

    private static String run(ProcessBuilder builder) throws IOException, InterruptedException {
        Process process;
        try {
            process = builder.start();
        } catch (IOException _) {
            return null;
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", builder.command()) + " failed:\n" + output);
        }
        return output;
    }
}
