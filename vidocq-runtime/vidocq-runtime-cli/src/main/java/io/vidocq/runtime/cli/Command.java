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
package io.vidocq.runtime.cli;

import io.vidocq.runtime.cli.build.BuildType;
import io.vidocq.runtime.cli.build.DockerKind;
import io.vidocq.runtime.cli.build.HttpsOptions;
import io.vidocq.runtime.cli.completion.Shell;

import java.nio.file.Path;
import java.util.List;

/**
 * Sealed hierarchy of every command the Vidocq CLI understands.
 * CliParser produces one instance; CommandRunner dispatches on it.
 */
public sealed interface Command {

    record Version() implements Command {}

    record Info() implements Command {}

    record Help(String topic) implements Command {}

    /**
     * {@code portExplicit} records whether {@code --port} was actually typed. Only then may the
     * runner override the port the application configured for itself — publishing the default on
     * every run would make {@code vidocq run} silently outrank the project's own
     * {@code vidocq.properties}.
     * <p>The record of {@code vidocq run} ({@code mvn vidocq:run}), and of {@code vidocq start}, its deprecated
     * name: it keeps the name of 0.4.0 (Vidocq/vidocq#779).
     * <p>{@code mavenProfiles} are the ids of {@code --maven-profile}, which Maven gets as {@code -P<ids>}; here and on
     * every command that runs the project's build.
     * <p>{@code https} are the HTTPS options typed ({@code --https-port}, {@code --tls-cert}, {@code --tls-key}),
     * {@link HttpsOptions#NONE} when none was.
     */
    record Start(int port, boolean portExplicit, Path configFile, boolean debug, List<String> mavenProfiles,
                 HttpsOptions https) implements Command {
        /** Without an HTTPS option. */
        Start(int port, boolean portExplicit, Path configFile, boolean debug, List<String> mavenProfiles) {
            this(port, portExplicit, configFile, debug, mavenProfiles, HttpsOptions.NONE);
        }

        static Start defaults() { return new Start(8080, false, null, false, List.of()); }
    }

    /**
     * See {@link Start} for the meaning of {@code portExplicit} and {@code mavenProfiles}. {@code profile} is the
     * Vidocq configuration profile of {@code -P}, not a Maven one. {@code https} holds
     * {@code --https-self-signed} too, which only the dev mode has.
     */
    record Dev(int port, boolean portExplicit, String profile, boolean debug, List<String> mavenProfiles,
               HttpsOptions https) implements Command {
        /** Without an HTTPS option. */
        Dev(int port, boolean portExplicit, String profile, boolean debug, List<String> mavenProfiles) {
            this(port, portExplicit, profile, debug, mavenProfiles, HttpsOptions.NONE);
        }

        static Dev defaults() { return new Dev(8080, false, "dev", false, List.of()); }
    }

    /**
     * {@code vidocq test}: the tests on every change, without the application ({@code mvn vidocq:test}); {@code once}
     * runs every test once and exits, for CI and scripts.
     */
    record ContinuousTest(boolean once, List<String> mavenProfiles) implements Command {}

    /**
     * {@code vidocq idea}: the IntelliJ run configurations ({@code mvn vidocq:idea}).
     *
     * @param check {@code null} to write them, {@code "true"} or {@code "strict"} to only check them
     * @param kind  {@code null} for the goal's default, else {@code maven} or {@code application}
     */
    record Idea(String check, String kind) implements Command {}

    /**
     * {@code vidocq vscode}: the {@code .vscode/} settings, tasks and debug configuration ({@code mvn vidocq:vscode}).
     *
     * @param check only check the files, write nothing
     */
    record Vscode(boolean check) implements Command {}

    /**
     * {@code vidocq eclipse}: the {@code .eclipse/} run and debug configurations ({@code mvn vidocq:eclipse}).
     *
     * @param check only check the files, write nothing
     */
    record Eclipse(boolean check) implements Command {}

    /**
     * {@code vidocq doctor}: the environment and project checks.
     *
     * @param verbose also print the hints of the checks that pass
     * @param fix     first repair what the tooling knows how to (Vidocq/vidocq#339)
     */
    record Doctor(boolean verbose, boolean fix) implements Command {
        static Doctor defaults() { return new Doctor(false, false); }
    }

    /** {@code vidocq create}: the project {@link io.vidocq.runtime.tooling.ProjectScaffolder} writes. */
    record Create(io.vidocq.runtime.tooling.ProjectSpec spec) implements Command {}

    /**
     * {@code vidocq create} without {@code --name}: on a console, {@link CreatePrompts} asks for the name, and for
     * the group id and the extensions the command line left out (Vidocq/vidocq#339).
     */
    record CreateInteractively(String groupId, String pkg, java.util.Set<String> extensions, String parentVersion,
                               boolean main, boolean openModule, boolean withParent) implements Command {
        public CreateInteractively {
            extensions = java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(extensions));
        }

        /** Without the parent (the default from 0.4.0). */
        public CreateInteractively(String groupId, String pkg, java.util.Set<String> extensions, String parentVersion,
                                   boolean main, boolean openModule) {
            this(groupId, pkg, extensions, parentVersion, main, openModule, false);
        }
    }

    /**
     * {@code vidocq pom convert --to parentless|parent [--check]}: the project's pom in the other style, through
     * {@link io.vidocq.runtime.tooling.PomConverter} (Vidocq/vidocq#380). {@code check} reports only.
     */
    record PomConvert(io.vidocq.runtime.tooling.PomConverter.Target target, boolean check) implements Command {}

    /**
     * {@code vidocq pom upgrade [--to <version>|--release|--snapshot] [--check]}: the project's pom on another
     * Vidocq version, through {@link io.vidocq.runtime.tooling.PomUpgrader} (Vidocq/vidocq#510). {@code to} is
     * {@code null} when the {@code channel} chooses; {@code check} reports only.
     */
    record PomUpgrade(String to, io.vidocq.runtime.cli.update.UpdatePlan.Channel channel, boolean check)
            implements Command {}

    record Build(
            BuildType type,
            DockerKind dockerKind,
            boolean offline,
            boolean skipTests,
            boolean dryRun,
            List<String> mavenProfiles,
            List<String> passthrough
    ) implements Command {}

    record Clean(
            boolean offline,
            boolean dryRun,
            List<String> mavenProfiles,
            List<String> passthrough
    ) implements Command {}

    sealed interface Extension extends Command {
        /** {@code refresh} bypasses the on-disk cache of the installed extensions. */
        record Listing(boolean installed, boolean available, boolean refresh) implements Extension {
            static Listing defaults() { return new Listing(true, false, false); }
        }
        record Add(java.util.List<String> ids) implements Extension {}
        record Remove(java.util.List<String> ids) implements Extension {}
    }

    sealed interface Config extends Command {
        record Get(String key) implements Config {}
        record Set(String key, String value) implements Config {}
        record Listing() implements Config {}
    }

    sealed interface Migrate extends Command {
        /**
         * {@code vidocq migrate analyze}: what moves to Vidocq from another runtime, read from the project's sources
         * (Vidocq/vidocq#1402). It writes nothing.
         *
         * @param directory      the project, {@code null} for the current directory
         * @param from           one of {@link io.vidocq.runtime.tooling.MigrationTable#sources()}, {@code null} to find
         *                       it in the project
         * @param failOnBlockers exit with 1 when the report has a blocker
         */
        record Analyze(Path directory, String from, boolean failOnBlockers) implements Migrate {}
    }

    record Completion(Shell shell) implements Command {}

    /** {@code update [--check]}: install the latest CLI of the running one's channel. */
    record Update(boolean checkOnly, io.vidocq.runtime.cli.update.UpdatePlan.Channel channel) implements Command {}

    /** {@code completion install|uninstall [shell]}; a {@code null} shell is read from {@code $SHELL}. */
    record CompletionSetup(Shell shell, boolean install) implements Command {}

    /** A command token that is not a built-in; dispatched to a CLI plugin. */
    record Plugin(String name, List<String> args) implements Command {}
}
