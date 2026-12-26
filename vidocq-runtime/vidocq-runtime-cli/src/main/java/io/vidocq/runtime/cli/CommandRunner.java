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
import io.vidocq.runtime.cli.build.DockerBuild;
import io.vidocq.runtime.cli.build.MavenInvocation;
import io.vidocq.runtime.cli.build.MavenLauncher;
import io.vidocq.runtime.cli.build.RunGoals;
import io.vidocq.runtime.cli.completion.CommandCatalog;
import io.vidocq.runtime.cli.completion.CompletionScripts;
import io.vidocq.runtime.cli.completion.Shell;
import io.vidocq.runtime.cli.completion.ShellSetup;
import io.vidocq.runtime.cli.ext.ExtensionCache;
import io.vidocq.runtime.cli.ext.ProjectExtensions;
import io.vidocq.runtime.cli.ext.TempFiles;
import io.vidocq.runtime.cli.spi.CliPlugins;
import io.vidocq.runtime.cli.spi.VidocqCliPlugin;
import io.vidocq.runtime.cli.update.CliInstaller;
import io.vidocq.runtime.cli.update.HttpDownloads;
import io.vidocq.runtime.cli.update.PomUpgradeTarget;
import io.vidocq.runtime.cli.update.UpdateNotice;
import io.vidocq.runtime.cli.update.UpdatePlan;
import io.vidocq.runtime.tooling.ConfigFile;
import io.vidocq.runtime.tooling.ConfigFileText;
import io.vidocq.runtime.tooling.ConfigKeys;
import io.vidocq.runtime.tooling.Diagnostic;
import io.vidocq.runtime.tooling.Diagnostics;
import io.vidocq.runtime.tooling.DoctorFacts;
import io.vidocq.runtime.tooling.DoctorReport;
import io.vidocq.runtime.tooling.ExtensionEditor;
import io.vidocq.runtime.tooling.ExtensionJars;
import io.vidocq.runtime.tooling.KnownExtensions;
import io.vidocq.runtime.tooling.MigrationAnalyzer;
import io.vidocq.runtime.tooling.MigrationReport;
import io.vidocq.runtime.tooling.ProjectFiles;
import io.vidocq.runtime.tooling.PropertiesText;
import io.vidocq.runtime.tooling.ProjectDoctor;
import io.vidocq.runtime.tooling.ProjectScaffolder;
import io.vidocq.runtime.tooling.ProjectSummary;
import io.vidocq.runtime.tooling.RegistryEntry;
import io.vidocq.runtime.tooling.Reporter;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
/**
 * Dispatches a parsed {@link Command} to its implementation.
 * Uses pattern-matching switch so the compiler enforces exhaustiveness
 * as the sealed hierarchy grows.
 */
public final class CommandRunner {

    private static final String POM_XML = "pom.xml";
    private static final String CANNOT_WRITE = "Cannot write ";
    /** The Unix launcher of an installed CLI, under its {@code bin} directory. */
    private static final String LAUNCHER = "vidocq";

    private CommandRunner() {}

    public static int run(Command command) {
        return switch (command) {
            case Command.Version _             -> runVersion();
            case Command.Info _                -> runInfo(Path.of("").toAbsolutePath());
            case Command.Help h                -> runHelp(h);
            case Command.Start s               -> runStart(s);
            case Command.Dev d                 -> runDev(d);
            case Command.Doctor doc            -> runDoctor(doc);
            case Command.ContinuousTest(boolean once, List<String> mavenProfiles) -> runMaven(goals(command),
                    MavenInvocation.Options.withProfiles(mavenProfiles), false, testBanner(once));
            case Command.Idea(String check, _) -> runMaven(goals(command),
                    MavenInvocation.Options.none(), false,
                    progress(check != null, "the IntelliJ run configurations"));
            case Command.Vscode(boolean check) -> runMaven(goals(command), MavenInvocation.Options.none(),
                    false, progress(check, "the VS Code files in .vscode/"));
            case Command.Eclipse(boolean check) -> runMaven(goals(command), MavenInvocation.Options.none(),
                    false, progress(check, "the Eclipse configurations in .eclipse/"));
            case Command.Create c              -> runCreate(c);
            case Command.CreateInteractively c -> runCreateInteractively(c);
            case Command.PomConvert p          -> runPomConvert(p, Path.of(""));
            case Command.PomUpgrade p          -> runPomUpgrade(p, Path.of(""));
            case Command.Migrate m             -> switch (m) {
                case Command.Migrate.Analyze a  -> runMigrateAnalyze(a, Path.of("").toAbsolutePath());
            };
            case Command.Build b               -> runBuild(b);
            case Command.Clean cl              -> runClean(cl);
            case Command.Config cfg            -> switch (cfg) {
                case Command.Config.Get g       -> runConfigGet(g, Path.of("").toAbsolutePath());
                case Command.Config.Set s       -> runConfigSet(s, Path.of("").toAbsolutePath());
                case Command.Config.Listing _   -> runConfigList(Path.of("").toAbsolutePath());
            };
            case Command.Completion comp       -> runCompletion(comp);
            case Command.CompletionSetup setup -> runCompletionSetup(setup);
            case Command.Update u              -> runUpdate(u);
            case Command.Plugin p              -> runPlugin(p);
            case Command.Extension e           -> switch (e) {
                case Command.Extension.Listing l -> runExtensionList(l);
                case Command.Extension.Add a     -> runExtensionAdd(a);
                case Command.Extension.Remove r  -> runExtensionRemove(r);
            };
        };
    }

    /**
     * The Maven arguments of a command that runs a goal of the Vidocq plugin ({@code vidocq run} runs
     * {@code vidocq:run}, ...), empty for a command that runs in the CLI's own process: what
     * {@code CliGoalAlignmentTest} checks against the plugin's descriptor (Vidocq/vidocq#779).
     */
    static Optional<List<String>> mavenGoals(Command command) {
        return Optional.ofNullable(switch (command) {
            case Command.Start s -> RunGoals.run(s.portExplicit(), s.port(), s.configFile() == null ? null
                    : s.configFile().toAbsolutePath(), s.debug(), s.https());
            case Command.Dev d -> RunGoals.dev(d.profile(), d.portExplicit(), d.port(), d.debug(), d.https());
            case Command.ContinuousTest t -> RunGoals.test(t.once());
            case Command.Idea(String check, String kind) -> RunGoals.idea(check, kind);
            case Command.Vscode(boolean check) -> RunGoals.vscode(check);
            case Command.Eclipse(boolean check) -> RunGoals.eclipse(check);
            default -> null;
        });
    }

    private static List<String> goals(Command command) {
        return mavenGoals(command).orElseThrow();
    }

    // -------------------------------------------------------------------------
    // Command implementations
    // -------------------------------------------------------------------------

    private static int runVersion() {
        System.out.println(CliOutput.bold("Vidocq CLI ") + Version.cliDisplay());
        return 0;
    }

    /**
     * The environment, then a summary of the project in {@code cwd} read from its files: no Maven run, the detailed
     * list of extensions being {@code vidocq extension list}'s (Vidocq/vidocq#353).
     */
    static int runInfo(Path cwd) {
        CliOutput.println(CliOutput.bold("Environment"));
        infoLine("CLI version:", Version.cliDisplay());
        infoLine("Runtime for new projects:", Version.runtime());
        infoLine("Java version:", System.getProperty("java.version"));
        infoLine("JVM:", System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version"));
        infoLine("OS:", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        CliOutput.println();
        CliOutput.println(CliOutput.bold("Project"));
        if (!Files.isRegularFile(cwd.resolve(POM_XML))) {
            CliOutput.println(CliOutput.dim("  (no pom.xml in this directory)"));
            return 0;
        }
        ProjectSummary summary;
        try {
            summary = ProjectSummary.read(cwd, System::getenv);
        } catch (IOException e) {
            CliOutput.error("Cannot read the project: " + e.getMessage());
            return 1;
        }
        infoLine("Main module:", orUnknown(CliOutput.text(summary.mainModule())));
        infoLine("Runtime version:", orUnknown(CliOutput.text(summary.runtimeVersion())));
        infoLine("Extensions:", summary.extensions().size() + " declared"
                + CliOutput.dim("  (vidocq extension list for the details, transitive ones included)"));
        infoLine("Profile:", summary.profile() == null
                ? "none" + CliOutput.dim("  (vidocq dev runs with dev)")
                : CliOutput.text(summary.profile()) + CliOutput.dim("  (" + summary.profileSource() + ")"));
        return 0;
    }

    private static void infoLine(String label, String value) {
        System.out.printf("  %-26s %s%n", label, value);
    }

    private static String orUnknown(String value) {
        return value == null ? CliOutput.dim("unknown") : value;
    }

    /**
     * Prints the extensions on the runtime classpath of the project in the working
     * directory, transitive ones included. Resolving it runs Maven, hence slow.
     *
     * @return {@code 0}, or {@code 1} when there is no project or Maven failed
     */
    private static int printProjectExtensions(String title, boolean refresh) {
        CliOutput.println(CliOutput.bold(title));
        Path cwd = Path.of("").toAbsolutePath();
        if (!Files.isRegularFile(cwd.resolve(POM_XML))) {
            CliOutput.println(CliOutput.dim("  (no pom.xml in the current directory)"));
            return 1;
        }
        var resolution = resolveProjectExtensions(cwd, refresh);
        return switch (resolution) {
            case ProjectExtensions.Resolution.Failed(var reason, var mavenOutput) -> {
                CliOutput.error("Could not resolve the project's dependencies: " + reason);
                if (!mavenOutput.isBlank()) {
                    System.err.println(mavenOutput);
                }
                yield 1;
            }
            case ProjectExtensions.Resolution.Resolved(var extensions, _, _, var cached) -> {
                if (extensions.isEmpty()) {
                    CliOutput.println(CliOutput.dim(
                            "  (none — add one with 'vidocq extension add <id>')"));
                }
                extensions.forEach(ext ->
                        System.out.printf("  %s %-26s %s%s%n",
                                CliOutput.green("✔"),
                                ext.id(),
                                CliOutput.dim(ext.artifact().toString()),
                                ext.direct() ? "" : CliOutput.dim("  (transitive)")));
                if (cached) {
                    CliOutput.println(CliOutput.dim(
                            "  (cached — 'vidocq extension list --refresh' resolves again)"));
                }
                yield 0;
            }
        };
    }

    private static int runHelp(Command.Help h) {
        CliParser.printHelp(h.topic());
        return 0;
    }

    /** {@code vidocq run}, or {@code vidocq start}, its deprecated name. */
    static int runStart(Command.Start start) {
        // The application would refuse to start on it too, after a build.
        if (start.configFile() != null && !Files.isRegularFile(start.configFile())) {
            CliOutput.error("--config: no such file: " + start.configFile().toAbsolutePath().normalize());
            return 1;
        }
        return runMaven(goals(start),
                MavenInvocation.Options.withProfiles(start.mavenProfiles()), false,
                "Starting the application" + (start.portExplicit() ? " on port " + start.port() : "") + "…");
    }

    private static int runDev(Command.Dev dev) {
        return runMaven(goals(dev),
                MavenInvocation.Options.withProfiles(dev.mavenProfiles()), false,
                "Starting " + CliOutput.bold("dev mode") + " (profile: " + dev.profile() + ")…");
    }

    private static int runDoctor(Command.Doctor doctor) {
        Path cwd = Path.of("").toAbsolutePath();
        return runDoctor(doctor, cwd, () -> switch (resolveProjectExtensions(cwd, false)) {
            case ProjectExtensions.Resolution.Resolved r ->
                    DoctorFacts.Extensions.found(r.extensions().size(), r.described(), r.runtimeCore(),
                            r.extensions().stream().anyMatch(e -> ExtensionJars.implementsConfig(e.artifact().file())));
            case ProjectExtensions.Resolution.Failed f   -> DoctorFacts.Extensions.failed(f.reason());
        });
    }

    /**
     * {@code vidocq doctor} on the project in {@code dir}. {@code extensions} counts its extensions and gives the
     * jars to read the descriptions of the configuration keys from: it is asked for a Vidocq project only, as it may
     * run Maven, once for the report, and once for the fix of a pom that does not declare the runtime.
     */
    static int runDoctor(Command.Doctor doctor, Path dir, Supplier<DoctorFacts.Extensions> extensions) {
        CliOutput.println(CliOutput.bold("Vidocq doctor — environment & project checks"));
        CliOutput.println();
        if (doctor.fix()) {
            fixProject(dir, extensions);
        }

        // The diagnosis of vidocq:doctor too (#779); only the styling and the way to fix are the CLI's.
        DoctorReport report = DoctorReport.of(dir, System.getenv("JAVA_HOME"), extensions);
        report.diagnostics().forEach(d -> printDiagnostic(d, doctor.verbose()));

        int exit = report.exitCode();
        CliOutput.println();
        if (exit == 0) {
            CliOutput.success(report.verdict());
        } else {
            CliOutput.error(report.verdict());
        }
        CliOutput.println(CliOutput.dim("  " + report.summaryLine()));
        if (doctor.verbose()) {
            CliOutput.println(CliOutput.dim("  Minimum Java: " + Diagnostics.MINIMUM_JAVA_VERSION));
        }
        return exit;
    }

    /** {@code vidocq doctor --fix}: the repairs, before the report. */
    private static void fixProject(Path dir, Supplier<DoctorFacts.Extensions> extensions) {
        try {
            DoctorReport.fix(dir, Version.runtime(), extensions, CLI_REPORTER);
        } catch (IOException e) {
            CliOutput.error("Could not fix the project: " + e.getMessage());
        }
        CliOutput.println();
    }

    private static void printDiagnostic(Diagnostic d, boolean verbose) {
        CliOutput.println(String.format("  %s %-17s %s", symbol(d.status()), d.name(), d.detail()));
        if (DoctorReport.showsHint(d, verbose)) {
            CliOutput.println("       " + CliOutput.dim("↳ " + d.hint()));
        }
        if (DoctorReport.showsFix(d)) {
            CliOutput.println("       " + CliOutput.dim("↳ Fix: vidocq doctor --fix"));
        }
    }

    private static String symbol(Diagnostic.Status status) {
        String symbol = DoctorReport.symbol(status);
        return switch (status) {
            case OK   -> CliOutput.green(symbol);
            case WARN -> CliOutput.yellow(symbol);
            case FAIL -> CliOutput.red(symbol);
        };
    }

    private static int runCreate(Command.Create create) {
        return runCreate(create, Path.of(""));
    }

    /** {@code vidocq create} without {@code --name}: the questions on a console, else the missing option. */
    private static int runCreateInteractively(Command.CreateInteractively create) {
        CreatePrompts.Prompter console = CreatePrompts.console();
        if (console == null) {
            throw new CliException("'create' requires --name <app-name>.");
        }
        return runCreate(new Command.Create(CreatePrompts.ask(create, console)));
    }

    /** {@code vidocq create} in {@code baseDir}. */
    static int runCreate(Command.Create create, Path baseDir) {
        CliOutput.info("Scaffolding project '" + CliOutput.bold(create.spec().name()) + "'…");
        try {
            ProjectScaffolder.scaffold(create.spec(), baseDir, Version.runtime(), CLI_REPORTER);
        } catch (Exception e) {
            CliOutput.error("Failed to create project: " + e.getMessage());
            return 1;
        }
        CliOutput.success("Project '" + create.spec().name() + "' created.");
        CliOutput.println();
        CliOutput.println("  Navigate:  " + CliOutput.cyan("cd " + create.spec().name()));
        nextSteps(create.spec().main()).forEach(CliOutput::println);
        return 0;
    }

    /** What {@code vidocq create} says to run next, the project written; {@code main}: it has a trampoline. */
    // package-private for the unit test.
    static List<String> nextSteps(boolean main) {
        List<String> lines = new ArrayList<>(List.of(
                "  Dev mode:  " + CliOutput.cyan("vidocq dev"),
                "  Test:      " + CliOutput.cyan("vidocq test"),
                "  Build:     " + CliOutput.cyan("vidocq build"),
                "  Run:       " + CliOutput.cyan("vidocq run")));
        if (!main) {
            lines.add("");
            lines.add("  " + CliOutput.dim("No main class: the runtime boots the app. Add " + CliOutput.cyan("--main")
                    + CliOutput.dim(" for an @VidocqMain trampoline (IDE Run, VidocqApp).")));
        }
        return lines;
    }

    /**
     * {@code vidocq pom convert} on the pom in {@code dir}: prints the diff, then writes the pom, unless
     * {@code --check}, which exits with 1 when a conversion is needed. A pom the converter does not recognise is
     * refused with its reason and left alone (Vidocq/vidocq#380).
     */
    static int runPomConvert(Command.PomConvert convert, Path dir) {
        Path pom = dir.resolve(POM_XML);
        if (!Files.isRegularFile(pom)) {
            CliOutput.error("No " + POM_XML + " in " + dir.toAbsolutePath() + ".");
            return 1;
        }
        String before;
        io.vidocq.runtime.tooling.PomConverter.Result result;
        try {
            before = Files.readString(pom);
            result = io.vidocq.runtime.tooling.PomConverter.convert(before, convert.target());
        } catch (IOException e) {
            CliOutput.error("Cannot read " + pom + ": " + e.getMessage());
            return 1;
        } catch (IllegalArgumentException e) {
            CliOutput.error(e.getMessage());
            return 1;
        }
        String style = convert.target().name().toLowerCase(java.util.Locale.ROOT);
        if (!result.changed()) {
            CliOutput.success(POM_XML + " already has the " + style + " style.");
            return 0;
        }
        CliOutput.println(io.vidocq.runtime.tooling.TextDiff.unified(before, result.pom()));
        if (convert.check()) {
            CliOutput.warning(POM_XML + " needs a conversion to the " + style + " style (run without --check).");
            return 1;
        }
        try {
            Files.writeString(pom, result.pom());
        } catch (IOException e) {
            CliOutput.error(CANNOT_WRITE + pom + ": " + e.getMessage());
            return 1;
        }
        CliOutput.success(POM_XML + " converted to the " + style + " style.");
        return 0;
    }

    /**
     * {@code vidocq migrate analyze}: prints the report of the project in {@code command.directory()}, or of
     * {@code cwd} when none is given, and writes nothing. Exits with 0 when the analysis is done, with 1 when
     * {@code --fail-on-blockers} is given and the report has a blocker, and with 2 when it cannot be done as asked: the
     * reason is on stderr and nothing is on stdout (Vidocq/vidocq#1402). What the analysis did not read is no failure.
     */
    static int runMigrateAnalyze(Command.Migrate.Analyze command, Path cwd) {
        Path directory = command.directory() == null ? cwd : cwd.resolve(command.directory());
        MigrationReport report;
        try {
            report = MigrationAnalyzer.analyze(directory, command.from());
        } catch (IllegalArgumentException e) {
            CliOutput.error(e.getMessage());
            return CliException.USAGE;
        }
        // The text names files and keys of the project: a control character of theirs is shown, never obeyed.
        CliOutput.print(report.toText().lines().map(CliOutput::text).collect(Collectors.joining("\n", "", "\n")));
        return command.failOnBlockers() && report.summary().noneYet() > 0 ? 1 : 0;
    }

    private static int runPomUpgrade(Command.PomUpgrade upgrade, Path dir) {
        try (HttpDownloads http = new HttpDownloads()) {
            return runPomUpgrade(upgrade, dir, http::fetch);
        }
    }

    /**
     * {@code vidocq pom upgrade} on the pom in {@code dir}: resolves the target (the catalogue {@code fetch} reads,
     * unless {@code --to}), prints the diff, then writes the pom, unless {@code --check}, which exits with 1 when an
     * upgrade is available. A pom whose Vidocq versions disagree, or that is not recognised, is refused with its
     * reason and left alone (Vidocq/vidocq#510).
     */
    static int runPomUpgrade(Command.PomUpgrade upgrade, Path dir, Function<String, Optional<String>> fetch) {
        Path pom = dir.resolve(POM_XML);
        if (!Files.isRegularFile(pom)) {
            CliOutput.error("No " + POM_XML + " in " + dir.toAbsolutePath() + ".");
            return 1;
        }
        try {
            String before = Files.readString(pom);
            String current = io.vidocq.runtime.tooling.PomUpgrader.current(before).version();
            String target = upgrade.to() != null ? upgrade.to() : resolvePomTarget(current, upgrade, fetch);
            if (target == null) {
                return 1;
            }
            var result = io.vidocq.runtime.tooling.PomUpgrader.upgrade(before, target);
            if (!result.changed()) {
                CliOutput.success(POM_XML + " already is on Vidocq " + current + ".");
                return 0;
            }
            CliOutput.println(io.vidocq.runtime.tooling.TextDiff.unified(before, result.pom()));
            result.notes().forEach(CliOutput::warning);
            if (upgrade.check()) {
                CliOutput.warning("Vidocq " + target + " is available (" + POM_XML + " is on " + current
                        + "): run without --check to upgrade.");
                return 1;
            }
            Files.writeString(pom, result.pom());
            CliOutput.success(POM_XML + " upgraded from Vidocq " + current + " to " + target + ".");
            return 0;
        } catch (IOException e) {
            CliOutput.error("Cannot read or write " + pom + ": " + e.getMessage());
            return 1;
        } catch (IllegalArgumentException e) {
            CliOutput.error(e.getMessage());
            return 1;
        }
    }

    /** The version the catalogue gives {@code current}, or {@code null} after saying it cannot be read. */
    private static String resolvePomTarget(String current, Command.PomUpgrade upgrade,
                                           Function<String, Optional<String>> fetch) {
        String central = env("VIDOCQ_CENTRAL", "https://repo1.maven.org/maven2") + CLI_PATH;
        String snapshots = env("VIDOCQ_SNAPSHOTS", "https://maven.vidocq.dev/snapshots") + CLI_PATH;
        Optional<String> target = PomUpgradeTarget.resolve(current, upgrade.channel(), fetch, central, snapshots);
        if (target.isEmpty()) {
            CliOutput.error("Could not read the Vidocq versions at " + central + " or " + snapshots
                    + ": use --to <version>.");
        }
        return target.orElse(null);
    }

    private static int runBuild(Command.Build build) {
        // vidocq build docker builds the image when Docker answers, and says it did not otherwise (BUG-20261030-17).
        var plan = DockerBuild.plan(build.type(), build.dockerKind(),
                build.type() == BuildType.DOCKER && DockerBuild.available(), build.passthrough());
        MavenInvocation.Options opts = new MavenInvocation.Options(build.offline(), build.skipTests(),
                build.mavenProfiles(), plan.passthrough());
        int code = runMaven(DockerBuild.goals(build.type(), build.dockerKind()), opts, build.dryRun(),
                "Building " + CliOutput.bold(build.type().label()) + "…", plan.done());
        if (code == 0 && plan.done() == null && !build.dryRun()) {
            CliOutput.warning(DockerBuild.unavailableMessage());
        }
        return code;
    }

    private static int runClean(Command.Clean clean) {
        MavenInvocation.Options opts = new MavenInvocation.Options(
                clean.offline(), false, clean.mavenProfiles(), clean.passthrough());
        return runMaven(List.of("clean"), opts, clean.dryRun(), "Cleaning build output…");
    }

    /** What {@code vidocq test} says before it hands over to Maven. */
    // package-private for the unit test.
    static String testBanner(boolean once) {
        return once ? "Running the tests once…" : "Starting " + CliOutput.bold("continuous testing") + "…";
    }

    private static int runMaven(List<String> goals, MavenInvocation.Options opts,
                                boolean dryRun, String banner) {
        return runMaven(goals, opts, dryRun, banner, "Done.");
    }

    /** Runs Maven; on success prints {@code done}, unless it is {@code null} (the caller says what happened). */
    private static int runMaven(List<String> goals, MavenInvocation.Options opts,
                                boolean dryRun, String banner, String done) {
        Path cwd = Path.of("").toAbsolutePath();
        String executable = MavenLauncher.resolveExecutable(cwd);
        List<String> command = MavenInvocation.command(executable, goals, opts);

        CliOutput.info(banner);
        CliOutput.println(CliOutput.dim("  $ " + String.join(" ", command)));
        if (dryRun) {
            CliOutput.println(CliOutput.dim("  (dry run — Maven not executed)"));
            return 0;
        }
        int code = MavenLauncher.run(command, cwd);
        if (code == 0) {
            if (done != null) {
                CliOutput.success(done);
            }
        } else {
            CliOutput.error("Maven exited with code " + code + ".");
        }
        return code;
    }

    /** {@code vidocq config get} in the project in {@code cwd}: the value alone on the standard output. */
    static int runConfigGet(Command.Config.Get get, Path cwd) {
        Path file = locateConfig(cwd);
        if (file == null) {
            return 1;
        }
        String text = readConfig(file);
        if (text == null) {
            return 1;
        }
        var value = PropertiesText.get(text, get.key());
        if (value.isEmpty()) {
            CliOutput.error("Key '" + get.key() + "' is not set.");
            return 1;
        }
        CliOutput.println(CliOutput.text(value.get()));
        return 0;
    }

    /**
     * {@code vidocq config set} in the project in {@code cwd}: writes the file its application reads, created if
     * needed; warns on a key no Vidocq module reads (#353).
     */
    static int runConfigSet(Command.Config.Set set, Path cwd) {
        Path file = ConfigFile.target(cwd);
        if (!Files.isRegularFile(cwd.resolve(POM_XML)) && !Files.isDirectory(file.getParent())) {
            CliOutput.error("No " + POM_XML + " in " + cwd + ": run 'vidocq config set' in the folder of the application.");
            return 1;
        }
        try {
            ProjectFiles.requireInside(cwd, file);
        } catch (IOException e) {
            CliOutput.error(CANNOT_WRITE + file + ": " + e.getMessage());
            return 1;
        }
        warnUnreadConfig(cwd);
        String text = Files.exists(file) ? readConfig(file) : "";
        if (text == null) {
            return 1;
        }
        String updated = PropertiesText.set(text, set.key(), set.value());
        try {
            ProjectFiles.write(cwd, file, updated);
        } catch (IOException e) {
            CliOutput.error(CANNOT_WRITE + file + ": " + e.getMessage());
            return 1;
        }
        CliOutput.success("Set " + CliOutput.bold(set.key()) + " = " + set.value()
                + CliOutput.dim("  (" + cwd.relativize(file) + ")"));
        if (!ConfigKeys.isKnown(set.key())) {
            CliOutput.warning("No Vidocq module reads '" + set.key() + "'."
                    + ConfigKeys.suggestion(set.key()).map(k -> " Did you mean '" + k + "'?").orElse(""));
        }
        return 0;
    }

    /** {@code vidocq config list} in the project in {@code cwd}. */
    static int runConfigList(Path cwd) {
        Path file = locateConfig(cwd);
        if (file == null) {
            return 1;
        }
        String text = readConfig(file);
        if (text == null) {
            return 1;
        }
        var entries = PropertiesText.entries(text);
        if (entries.isEmpty()) {
            CliOutput.println(CliOutput.dim("  (no properties set)"));
            return 0;
        }
        entries.forEach((k, v) -> CliOutput.println(CliOutput.text(k) + "=" + CliOutput.text(v)));
        return 0;
    }

    /** The file the application in {@code cwd} reads, or {@code null} after saying that there is none. */
    private static Path locateConfig(Path cwd) {
        warnUnreadConfig(cwd);
        Path file = ConfigFile.locate(cwd, Files::isRegularFile).orElse(null);
        if (file == null) {
            CliOutput.error("No " + cwd.relativize(ConfigFile.target(cwd)) + " in this project.");
        }
        return file;
    }

    /** On the error output: a script reads the other one. */
    private static void warnUnreadConfig(Path cwd) {
        ConfigFile.unread(cwd, Files::isRegularFile).ifPresent(file -> {
            String warning = CliOutput.yellow("⚠ ") + file.getFileName() + " at the root of the project is a file the"
                    + " application does not read: move its keys to " + cwd.relativize(ConfigFile.target(cwd))
                    + ", then delete it.";
            System.err.println(warning); // NOSONAR java:S106 - the messages of a command go to its error output
        });
    }

    private static String readConfig(Path file) {
        try {
            return ConfigFileText.read(file);
        } catch (IOException e) {
            CliOutput.error("Cannot read " + file + ": " + e.getMessage());
            return null;
        }
    }

    /** Where the CLI lives in a Maven repository, whose layout fixes it. */
    private static final String CLI_PATH = "/io/vidocq/runtime/vidocq-runtime-cli"; // NOSONAR java:S1075 - the repository layout

    private static int runUpdate(Command.Update update) {
        Path installed = installedCliDirectory();
        if (installed == null) {
            CliOutput.error("This CLI was not installed by install.sh or 'vidocq update' (no bin/vidocq"
                    + " next to its modules) — nothing to update.");
            return 1;
        }
        CliOutput.info("Current: " + Version.cliDisplay()
                + CliInstaller.installedBuild(installed).map(b -> " — build " + b).orElse(""));
        try (HttpDownloads http = new HttpDownloads()) {
            var decision = updatePlan(installed, http, update.channel());
            switch (decision) {
                case UpdatePlan.UpToDate(var current) -> {
                    CliOutput.success("Already up to date: " + current);
                    return 0;
                }
                case UpdatePlan.Unavailable(var reason) -> {
                    CliOutput.error("Could not check for updates: " + reason);
                    return 1;
                }
                case UpdatePlan.Update(var version, var zipUrl, var build) -> {
                    String label = version + build.map(b -> " (build " + b + ")").orElse("");
                    if (update.checkOnly()) {
                        CliOutput.info("Update available: " + label + " — run 'vidocq update" + update.channel().flag() + "'.");
                        return 0;
                    }
                    CliOutput.info("Downloading " + zipUrl);
                    Path zip = TempFiles.createFile("vidocq-cli", ".zip");
                    Path target;
                    try {
                        // A release carries the signature of the release key; a SNAPSHOT build is not signed.
                        if (build.isPresent()) {
                            http.downloadVerified(zipUrl, zip);
                        } else {
                            http.downloadSigned(zipUrl, zip);
                        }
                        target = CliInstaller.install(zip, installed.getParent(), version, build);
                    } finally {
                        Files.deleteIfExists(zip);
                    }
                    CliOutput.success("Installed " + label + " in " + target);
                    if (!target.equals(installed)) {
                        retargetLauncher(target);
                    }
                    refreshCompletion(target);
                    return 0;
                }
            }
        } catch (IOException e) {
            CliOutput.error("Update failed: " + e.getMessage());
            return 1;
        }
    }

    /** What {@code vidocq update} would install in place of the CLI installed in {@code installed}. */
    private static UpdatePlan.Decision updatePlan(Path installed, HttpDownloads http,
                                                 UpdatePlan.Channel channel) {
        String central = env("VIDOCQ_CENTRAL", "https://repo1.maven.org/maven2") + CLI_PATH;
        String snapshots = env("VIDOCQ_SNAPSHOTS",
                "https://maven.vidocq.dev/snapshots") + CLI_PATH;
        return UpdatePlan.plan(Version.cli(), CliInstaller.installedBuild(installed), Version.buildTimestamp(),
                http::fetch, central, snapshots, channel);
    }

    /**
     * The notice of a newer build to give after {@code command} (#353). None after a command whose output a script
     * reads, after the update itself, off a terminal, for a CLI that install.sh or 'vidocq update' did not install,
     * or within a day of the last check.
     */
    @SuppressWarnings("SystemConsoleNull") // still null when the JVM has no console: its Javadoc says "if any"
    static UpdateNotice updateNotice(Command command) {
        if (command instanceof Command.Version || command instanceof Command.Completion
                || command instanceof Command.CompletionSetup || command instanceof Command.Update
                || command instanceof Command.Config.Get) {
            return UpdateNotice.NONE;
        }
        Path installed = installedCliDirectory();
        Console console = System.console();
        if (installed == null || !UpdateNotice.due(System::getenv, console != null && console.isTerminal(),
                updateStamp(), Instant.now())) {
            return UpdateNotice.NONE;
        }
        return UpdateNotice.start(() -> {
            try (HttpDownloads http = new HttpDownloads()) {
                return updatePlan(installed, http, UpdatePlan.Channel.INSTALLED);
            }
        });
    }

    /** The user's home directory, where the CLI keeps its caches and settings. */
    private static Path userHome() {
        return Path.of(System.getProperty("user.home", "."));
    }

    /** When the update notice last checked. */
    static Path updateStamp() {
        return userHome().resolve(".vidocq").resolve("cache")
                .resolve("update-check");
    }

    /** {@code <root>/<version>} holding this CLI's {@code modules/} and {@code bin/vidocq}, or {@code null}. */
    private static Path installedCliDirectory() {
        try {
            Path jar = Path.of(CommandRunner.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path modules = jar.getParent();
            Path dir = modules == null ? null : modules.getParent();
            return dir != null && "modules".equals(String.valueOf(modules.getFileName()))
                    && Files.isRegularFile(dir.resolve("bin").resolve(LAUNCHER)) ? dir : null;
        } catch (Exception _) {
            return null;
        }
    }

    private static void retargetLauncher(Path target) throws IOException {
        Path bin = Path.of(env("VIDOCQ_BIN", userHome()
                .resolve(".local").resolve("bin").toString()));
        Path launcher = bin.resolve(LAUNCHER);
        var retargeted = Files.isRegularFile(launcher)
                ? CliInstaller.retargetLauncher(Files.readString(launcher), target)
                : Optional.<String>empty();
        if (retargeted.isPresent()) {
            Files.writeString(launcher, retargeted.get());
            CliOutput.success("Launcher " + launcher + " now runs " + target.getFileName());
        } else {
            CliOutput.warning("Could not update a launcher at " + launcher + " — run "
                    + target.resolve("bin").resolve(LAUNCHER) + " or point your PATH at it.");
        }
    }

    private static void refreshCompletion(Path target) {
        Path home = userHome();
        for (Shell shell : Shell.values()) {
            if (!Files.isRegularFile(ShellSetup.scriptFile(shell, home))) {
                continue;
            }
            try {
                Process p = new ProcessBuilder(target.resolve("bin").resolve(LAUNCHER).toString(),
                        "completion", "install", shell.token())
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (p.waitFor() == 0) {
                    CliOutput.success("Completion script refreshed for " + shell.token());
                }
            } catch (IOException e) {
                CliOutput.warning("Could not refresh the " + shell.token() + " completion: " + e.getMessage());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Identifies this CLI build in the completion scripts it writes. */
    static String completionStamp() {
        return Version.cli() + " " + Version.buildTimestamp();
    }

    /**
     * Rewrites the installed completion scripts another CLI build wrote: a CLI replaced
     * without 'vidocq update' (a manual install, a local build) still completes its own
     * commands. Cheap: at most one small file read per shell.
     */
    static void refreshStaleCompletion() {
        ShellSetup.refreshStale(userHome(), completionStamp(),
                shell -> CompletionScripts.script(shell, CommandCatalog.COMMANDS, completionStamp()));
    }

    private static int runCompletionSetup(Command.CompletionSetup setup) {
        Shell shell;
        try {
            shell = setup.shell() != null ? setup.shell() : ShellSetup.detect(System.getenv("SHELL"));
        } catch (IllegalArgumentException e) {
            CliOutput.error(e.getMessage());
            return 1;
        }
        Path home = userHome();
        Path rc = ShellSetup.rcFile(shell, home);
        Path script = ShellSetup.scriptFile(shell, home);
        try {
            String before = Files.isRegularFile(rc) ? Files.readString(rc) : "";
            if (setup.install()) {
                Files.createDirectories(script.getParent());
                Files.writeString(script, CompletionScripts.script(shell, CommandCatalog.COMMANDS,
                        completionStamp()));
                String after = ShellSetup.withBlock(before, script);
                if (!after.equals(before)) {
                    Files.writeString(rc, after);
                }
                CliOutput.success("Completion script written to " + script);
                CliOutput.success((after.equals(before) ? "Already sourced from " : "Sourced from ") + rc);
                CliOutput.println(CliOutput.dim("  open a new terminal, or run: source " + rc));
            } else {
                String after = ShellSetup.withoutBlock(before);
                if (!after.equals(before)) {
                    Files.writeString(rc, after);
                    CliOutput.success("Removed the completion block from " + rc);
                } else {
                    CliOutput.info("No completion block in " + rc);
                }
                if (Files.deleteIfExists(script)) {
                    CliOutput.success("Deleted " + script);
                }
            }
            return 0;
        } catch (IOException e) {
            CliOutput.error("Could not set up completion: " + e.getMessage());
            return 1;
        }
    }

    private static int runCompletion(Command.Completion completion) {
        System.out.print(CompletionScripts.script(completion.shell(), CommandCatalog.COMMANDS,
                completionStamp()));
        return 0;
    }

    private static int runPlugin(Command.Plugin plugin) {
        VidocqCliPlugin impl = CliPlugins.find(plugin.name()).orElse(null);
        if (impl == null) {
            CliOutput.error("Unknown command '" + plugin.name() + "'. Run 'vidocq help' for usage.");
            return 1;
        }
        return impl.run(plugin.args().toArray(new String[0]));
    }

    private static int runExtensionList(Command.Extension.Listing listing) {
        int exit = 0;
        if (listing.installed()) {
            exit = printProjectExtensions("Installed extensions:", listing.refresh());
        }
        if (listing.available()) {
            if (listing.installed()) {
                CliOutput.println();
            }
            CliOutput.println(CliOutput.bold("Available extensions:"));
            // The catalog built into this CLI, by family (#353): a remote catalog belongs with #17.
            KnownExtensions.catalogByFamily().forEach((family, entries) -> {
                if (!entries.isEmpty()) {
                    CliOutput.println();
                    CliOutput.println("  " + CliOutput.bold(family.title()));
                    for (RegistryEntry e : entries) {
                        System.out.printf("    %s %-28s %s%n", CliOutput.cyan("•"), e.id(),
                                CliOutput.dim(e.description()));
                    }
                }
            });
            CliOutput.println();
            CliOutput.println(CliOutput.dim("  Add one with 'vidocq extension add <id>'."));
        }
        return exit;
    }

    /** Answers from the on-disk cache when it holds, otherwise runs (and announces) Maven. */
    private static ProjectExtensions.Resolution resolveProjectExtensions(Path cwd, boolean refresh) {
        Path cacheFile = ExtensionCache.fileFor(userHome()
                .resolve(".vidocq").resolve("cache").resolve("project-extensions"), cwd);
        if (!refresh) {
            var cached = ProjectExtensions.fromCache(cwd, cacheFile);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        CliOutput.println(CliOutput.dim("  resolving the project's runtime dependencies with Maven…"));
        return ProjectExtensions.resolveAndCache(cwd, MavenLauncher.resolveExecutable(cwd), cacheFile);
    }

    private static int runExtensionAdd(Command.Extension.Add add) {
        return editPom(Path.of("").toAbsolutePath(), add.ids(), true);
    }

    private static int runExtensionRemove(Command.Extension.Remove remove) {
        return editPom(Path.of("").toAbsolutePath(), remove.ids(), false);
    }

    /** How the shared project editing reports on the terminal. */
    private static final Reporter CLI_REPORTER = new Reporter() {
        @Override
        public void success(String message, String detail) {
            CliOutput.success(detail.isEmpty() ? message : message + CliOutput.dim("  (" + detail + ")"));
        }

        @Override
        public void note(String message) {
            CliOutput.println("  " + CliOutput.dim(message));
        }

        @Override
        public void warning(String message) {
            CliOutput.warning(message);
        }

        @Override
        public void error(String message) {
            CliOutput.error(message);
        }
    };

    /**
     * Adds (or removes) the {@code module-info.java} directives of {@code ids}, when the
     * project has one.
     *
     * @return whether the file changed
     */
    static boolean updateModuleInfo(Path projectDir, List<String> ids, boolean add) {
        return ExtensionEditor.updateModuleInfo(projectDir, ids, add, CLI_REPORTER);
    }

    /**
     * {@code vidocq extension add} ({@code add}) or {@code remove} on the project in {@code projectDir}: the
     * edit {@code vidocq:add-extension} and {@code vidocq:remove-extension} make too (#314).
     */
    static int editPom(Path projectDir, List<String> ids, boolean add) {
        ExtensionEditor.Outcome outcome = ExtensionEditor.edit(projectDir, ids, add, Version.runtime(), CLI_REPORTER);
        if (!outcome.succeeded()) {
            return 1;
        }
        CliOutput.println();
        if (outcome.pomChanged()) {
            CliOutput.success("pom.xml updated.");
            CliOutput.println(CliOutput.dim(
                    "  Run 'mvn package' (or './mvnw package' if present) to fetch the new dependencies."));
        } else {
            CliOutput.info(outcome.moduleInfoChanged() ? "pom.xml left untouched." : "No changes — pom.xml left untouched.");
        }
        if (add) {
            ProjectDoctor.notAnApplicationYet(projectDir).ifPresent(lacking -> {
                CliOutput.warning(lacking);
                CliOutput.println(CliOutput.dim("  Run 'vidocq doctor --fix' to write what is missing."));
            });
        }
        return 0;
    }

    /** What a goal that writes, or with {@code check} checks, IDE files says while Maven runs. */
    static String progress(boolean check, String files) {
        return (check ? "Checking " : "Writing ") + files + "…";
    }
}
