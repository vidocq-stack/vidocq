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
import io.vidocq.runtime.cli.completion.ShortOptions;
import io.vidocq.runtime.cli.spi.CliPlugins;
import io.vidocq.runtime.cli.spi.VidocqCliPlugin;
import io.vidocq.runtime.cli.update.UpdatePlan;
import io.vidocq.runtime.tooling.KnownExtensions;
import io.vidocq.runtime.tooling.MigrationTable;
import io.vidocq.runtime.tooling.PomConverter;
import io.vidocq.runtime.tooling.ProjectSpec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Converts a raw {@code String[]} argv into a typed {@link Command}.
 * No external dependency — hand-rolled to stay zero-dep.
 */
public final class CliParser {

    /** The command of {@code vidocq:run} (Vidocq/vidocq#779). */
    private static final String RUN = "run";
    /** {@link #RUN}'s name up to 0.4.0, still parsed, hidden from the help and from completion. */
    private static final String START = "start";
    private static final String DOCTOR = "doctor";
    private static final String DEBUG = "--debug";
    private static final String CHECK = "--check";
    private static final String ONCE = "--once";
    private static final String VSCODE = "vscode";
    private static final String ECLIPSE = "eclipse";
    private static final String OPTIONS = "Options:";
    private static final String CREATE = "create";
    private static final String BUILD = "build";
    private static final String CLEAN = "clean";
    private static final String UPDATE = "update";
    private static final String EXTENSION = "extension";
    private static final String CONFIG = "config";
    private static final String COMPLETION = "completion";
    private static final String POM = "pom";
    private static final String MIGRATE = "migrate";
    private static final String MIGRATE_ANALYZE = "migrate analyze";
    private static final String FROM = "--from";
    private static final String FAIL_ON_BLOCKERS = "--fail-on-blockers";
    private static final String RELEASE_OPTION = "--release";
    private static final String SNAPSHOT_OPTION = "--snapshot";
    /** The built-in commands that show their own help on {@code --help}. */
    private static final Set<String> HELP_TOPICS = Set.of(RUN, "dev", DOCTOR, "test", "idea", VSCODE, ECLIPSE, CREATE,
            BUILD, CLEAN, CONFIG, COMPLETION, UPDATE, EXTENSION, POM, MIGRATE);
    private static final String DRY_RUN = "--dry-run";
    private static final String PORT = "--port";
    private static final String HTTPS_PORT = "--https-port";
    private static final String TLS_CERT = "--tls-cert";
    private static final String TLS_KEY = "--tls-key";
    private static final String HTTPS_SELF_SIGNED = "--https-self-signed";
    private static final String FILE_VALUE = " <file>";
    private static final String HTTPS_PORT_HELP = "HTTPS listening port (vidocq.https.port), 0 for any free port";
    private static final String TLS_CERT_HELP = "PEM certificate chain of the HTTPS listener (vidocq.tls.cert)";
    private static final String TLS_KEY_HELP = "Its PKCS#8 private key, PEM (vidocq.tls.key)";
    private static final String OFFLINE = "--offline";
    private static final String CONFIG_OPTION = "--config";
    private static final String PROFILE_OPTION = "--profile";
    private static final String NAME_OPTION = "--name";
    private static final String GROUP_ID_OPTION = "--group-id";
    private static final String EXTENSION_OPTION = "--extension";
    private static final String KIND = "--kind";
    private static final String MAVEN_PROFILE = "--maven-profile";
    private static final String PASS_THROUGH = "--";
    private static final String MAVEN_PROFILE_NAME = MAVEN_PROFILE + " <ids>";
    private static final String MAVEN_PROFILE_HELP = "Maven profiles to activate (-P<ids>), comma-separated, repeatable";
    private static final String PASS_THROUGH_NAME = PASS_THROUGH + " <args...>";
    private static final String PASS_THROUGH_HELP = "Pass everything after -- straight to Maven";
    private static final String EXAMPLES = "Examples:";

    private CliParser() {}

    public static Command parse(String[] args) {
        String topic = helpTopic(args);
        if (topic != null) {
            return new Command.Help(topic);
        }
        return switch (args[0]) {
            case "version", "--version", "-V" -> new Command.Version();
            case "info"                       -> new Command.Info();
            case "help", "--help", "-h"       -> new Command.Help(args.length > 1 ? args[1] : null);
            case RUN, START                   -> parseRun(args, 1);
            case "dev"                        -> parseDev(args, 1);
            case DOCTOR                     -> parseDoctor(args, 1);
            case "test"                       -> parseTest(args, 1);
            case "idea"                       -> parseIdea(args, 1);
            case VSCODE                       -> parseVscode(args, 1);
            case ECLIPSE                      -> parseEclipse(args, 1);
            case CREATE                     -> parseCreate(args, 1);
            case BUILD                      -> parseBuild(args, 1);
            case CLEAN                      -> parseClean(args, 1);
            case EXTENSION, "ext"             -> parseExtension(args, 1);
            case POM                          -> parsePom(args, 1);
            case MIGRATE                      -> parseMigrate(args, 1);
            case CONFIG                       -> parseConfig(args, 1);
            case COMPLETION                   -> parseCompletion(args, 1);
            case UPDATE                     -> parseUpdate(args, 1);
            default -> new Command.Plugin(args[0], rest(args, 1));
        };
    }

    /**
     * The help topic of {@code vidocq <command> … --help} (or {@code -h}), else {@code null}: a built-in command shows
     * its own help rather than refusing the option (BUG-20261030-17). After {@code --} the arguments are Maven's, and
     * a plugin parses its own.
     */
    private static String helpTopic(String[] args) {
        String topic = topicOf(args[0]);
        return HELP_TOPICS.contains(topic) && asksForHelp(args) ? topic : null;
    }

    /** The help topic of a command as typed: an alias shows the help of its command. */
    private static String topicOf(String command) {
        return switch (command) {
            case "ext" -> EXTENSION;
            case START -> RUN;
            default -> command;
        };
    }

    /**
     * The one line to print before running {@code args}, when its command is a deprecated name: {@code vidocq start}
     * still runs {@code vidocq run} (Vidocq/vidocq#779), as 0.4.0 users and tutorials type it.
     */
    public static Optional<String> deprecation(String[] args) {
        return args.length > 0 && START.equals(args[0])
                ? Optional.of("'vidocq start' is deprecated: it is 'vidocq run' now, the same command (mvn vidocq:run).")
                : Optional.empty();
    }

    /** Whether {@code --help} or {@code -h} comes after the command, before {@code --}. */
    private static boolean asksForHelp(String[] args) {
        for (int i = 1; i < args.length && !PASS_THROUGH.equals(args[i]); i++) {
            if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Sub-parsers
    // -------------------------------------------------------------------------

    /** {@code vidocq run}, or {@code vidocq start}: the record keeps its name of 0.4.0. */
    private static Command.Start parseRun(String[] args, int from) {
        int port = 8080;
        boolean portExplicit = false;
        Path config = null;
        boolean debug = false;
        HttpsArguments https = new HttpsArguments();
        List<String> mavenProfiles = new ArrayList<>();
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case PORT, "-p"       -> { port = parseInt(next(it, PORT), PORT); portExplicit = true; }
                case CONFIG_OPTION, "-c"  -> config = Path.of(next(it, CONFIG_OPTION));
                case DEBUG        -> debug  = true;
                case MAVEN_PROFILE    -> mavenProfiles.addAll(mavenProfiles(it));
                default               -> {
                    if (!https.take(arg, it, false)) {
                        unknownOpt(arg, RUN);
                    }
                }
            }
        }
        return new Command.Start(port, portExplicit, config, debug, List.copyOf(mavenProfiles), https.options());
    }

    private static Command.Dev parseDev(String[] args, int from) {
        int port = 8080;
        boolean portExplicit = false;
        String profile = "dev";
        boolean debug = false;
        HttpsArguments https = new HttpsArguments();
        List<String> mavenProfiles = new ArrayList<>();
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case PORT, "-p"        -> { port = parseInt(next(it, PORT), PORT); portExplicit = true; }
                case PROFILE_OPTION, "-P" -> profile = next(it, PROFILE_OPTION);
                case DEBUG         -> debug   = true;
                case MAVEN_PROFILE     -> mavenProfiles.addAll(mavenProfiles(it));
                default                -> {
                    if (!https.take(arg, it, true)) {
                        unknownOpt(arg, "dev");
                    }
                }
            }
        }
        return new Command.Dev(port, portExplicit, profile, debug, List.copyOf(mavenProfiles), https.options());
    }

    /** The HTTPS options of {@code run} and {@code dev}, as they are typed. */
    private static final class HttpsArguments {
        private Integer port;
        private Path cert;
        private Path key;
        private boolean selfSigned;

        /**
         * Reads {@code arg} when it is an HTTPS option, with its value.
         *
         * @param dev whether the command is {@code dev}, the only one that takes {@code --https-self-signed}
         * @return {@code false} when {@code arg} is no HTTPS option of the command
         */
        boolean take(String arg, Iterator<String> it, boolean dev) {
            switch (arg) {
                case HTTPS_PORT -> port = httpsPort(next(it, HTTPS_PORT));
                case TLS_CERT -> cert = tlsFile(next(it, TLS_CERT), TLS_CERT);
                case TLS_KEY -> key = tlsFile(next(it, TLS_KEY), TLS_KEY);
                case HTTPS_SELF_SIGNED -> {
                    if (!dev) {
                        throw new CliException(HTTPS_SELF_SIGNED + " is an option of 'vidocq dev' alone: a"
                                + " self-signed certificate is for the developer's own machine. Give 'vidocq run' "
                                + TLS_CERT + " and " + TLS_KEY + ".");
                    }
                    selfSigned = true;
                }
                default -> {
                    return false;
                }
            }
            return true;
        }

        HttpsOptions options() {
            if (selfSigned && (cert != null || key != null)) {
                throw new CliException(HTTPS_SELF_SIGNED + " generates the certificate: leave out " + TLS_CERT
                        + " and " + TLS_KEY + ", or leave it out.");
            }
            return new HttpsOptions(port, cert, key, selfSigned);
        }

        private static Integer httpsPort(String raw) {
            int value = parseInt(raw, HTTPS_PORT);
            if (value < 0 || value > 65_535) {
                throw new CliException("Option " + HTTPS_PORT + " expects a port, 0 to 65535 (0: any free port),"
                        + " got: " + raw);
            }
            return value;
        }

        /** A comma would end the value in the list of system properties the goal reads. */
        private static Path tlsFile(String raw, String option) {
            if (raw.indexOf(',') >= 0) {
                throw new CliException("Option " + option + " cannot take a path with a comma: " + raw
                        + ". Set the key in vidocq.properties instead.");
            }
            return Path.of(raw);
        }
    }

    private static Command.ContinuousTest parseTest(String[] args, int from) {
        boolean once = false;
        List<String> mavenProfiles = new ArrayList<>();
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case ONCE          -> once = true;
                case MAVEN_PROFILE -> mavenProfiles.addAll(mavenProfiles(it));
                default            -> unknownOpt(arg, "test");
            }
        }
        return new Command.ContinuousTest(once, List.copyOf(mavenProfiles));
    }

    private static Command.Vscode parseVscode(String[] args, int from) {
        boolean check = false;
        for (String arg : Arrays.asList(args).subList(from, args.length)) {
            if (CHECK.equals(arg)) {
                check = true;
            } else {
                unknownOpt(arg, VSCODE);
            }
        }
        return new Command.Vscode(check);
    }

    private static Command.Eclipse parseEclipse(String[] args, int from) {
        boolean check = false;
        for (String arg : Arrays.asList(args).subList(from, args.length)) {
            if (CHECK.equals(arg)) {
                check = true;
            } else {
                unknownOpt(arg, ECLIPSE);
            }
        }
        return new Command.Eclipse(check);
    }

    private static Command.Idea parseIdea(String[] args, int from) {
        String check = null;
        String kind = null;
        Iterator<String> it = Arrays.asList(args).subList(from, args.length).iterator();
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case CHECK      -> check = "true";
                case "--strict" -> check = "strict";
                case KIND       -> kind  = next(it, KIND);
                default         -> unknownOpt(arg, "idea");
            }
        }
        return new Command.Idea(check, kind);
    }

    /** The value after an option, read from {@code it}. */
    private static String next(Iterator<String> it, String opt) {
        if (!it.hasNext()) throw new CliException("Option " + opt + " requires a value.");
        return it.next();
    }

    /**
     * The Maven profile ids of the {@code --maven-profile} value read from {@code it}: comma-separated, as Maven's own
     * {@code -P} reads them, so {@code !id} still deactivates one. An empty id is refused.
     */
    private static List<String> mavenProfiles(Iterator<String> it) {
        String value = next(it, MAVEN_PROFILE);
        List<String> ids = Arrays.stream(value.split(",", -1)).map(String::strip).toList();
        if (ids.contains("")) {
            throw new CliException("Option " + MAVEN_PROFILE + " expects Maven profile ids separated by commas, got: '"
                    + value + "'");
        }
        return ids;
    }

    private static Command.Doctor parseDoctor(String[] args, int from) {
        boolean verbose = false;
        boolean fix = false;
        for (int i = from; i < args.length; i++) {
            switch (args[i]) {
                case "--verbose", "-v" -> verbose = true;
                case "--fix"           -> fix = true;
                default                -> unknownOpt(args[i], DOCTOR);
            }
        }
        return new Command.Doctor(verbose, fix);
    }

    private static Command parseCreate(String[] args, int from) {
        String name = null;
        String groupId = null;
        String pkg = null;
        String parentVersion = null;
        boolean main = false;
        boolean openModule = false;
        boolean withParent = false;
        Set<String> extensions = new LinkedHashSet<>();
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case NAME_OPTION, "-n"      -> name    = next(it, NAME_OPTION);
                case GROUP_ID_OPTION, "-g"  -> groupId = next(it, GROUP_ID_OPTION);
                case "--package"         -> pkg     = next(it, "--package");
                case EXTENSION_OPTION, "-x" -> extensions.addAll(splitIds(next(it, EXTENSION_OPTION)));
                // The Vidocq version the project builds on; the parent's with --with-parent (#380).
                case "--vidocq-version", "--parent-version" -> parentVersion = next(it, arg);
                case "--with-parent"     -> withParent = true;
                case "--main"            -> main = true;
                case "--open-module"     -> openModule = true;
                default                  -> unknownOpt(arg, CREATE);
            }
        }
        if (name == null) {
            return new Command.CreateInteractively(groupId, pkg, extensions, parentVersion, main, openModule,
                    withParent);
        }
        try {
            return new Command.Create(ProjectSpec.of(name, groupId, pkg, extensions, parentVersion, main, openModule,
                    withParent, "--package <pkg>"));
        } catch (IllegalArgumentException e) {
            throw new CliException(e.getMessage());
        }
    }

    /** {@code vidocq pom convert ...} (Vidocq/vidocq#380) and {@code vidocq pom upgrade ...} (#510). */
    private static Command parsePom(String[] args, int from) {
        if (from < args.length && "convert".equals(args[from])) {
            return parsePomConvert(args, from + 1);
        }
        if (from < args.length && "upgrade".equals(args[from])) {
            return parsePomUpgrade(args, from + 1);
        }
        throw new CliException("'pom' takes a sub-command: convert or upgrade. Run 'vidocq help pom'.");
    }

    /** {@code vidocq migrate analyze ...} (Vidocq/vidocq#1402); a command line it cannot follow exits with 2. */
    private static Command parseMigrate(String[] args, int from) {
        if (from < args.length && "analyze".equals(args[from])) {
            return parseMigrateAnalyze(args, from + 1);
        }
        throw usage("'migrate' takes a sub-command: analyze. Run 'vidocq help migrate'.");
    }

    private static Command.Migrate.Analyze parseMigrateAnalyze(String[] args, int from) {
        Path directory = null;
        String source = null;
        boolean failOnBlockers = false;
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case FROM -> {
                    if (!it.hasNext()) {
                        throw usage("Option " + FROM + " requires a value: one of "
                                + String.join(", ", MigrationTable.sources()) + ".");
                    }
                    source = it.next();
                }
                case FAIL_ON_BLOCKERS -> failOnBlockers = true;
                default -> {
                    if (arg.startsWith("-")) {
                        throw usage("Unknown option '" + arg + "' for '" + MIGRATE_ANALYZE
                                + "'. Run 'vidocq help migrate'.");
                    }
                    if (directory != null) {
                        throw usage("'" + MIGRATE_ANALYZE + "' takes one directory, got: " + directory + " and " + arg
                                + ". Run 'vidocq help migrate'.");
                    }
                    directory = Path.of(arg);
                }
            }
        }
        return new Command.Migrate.Analyze(directory, source, failOnBlockers);
    }

    /** A command line that cannot be followed, for a command whose exit status 1 is its own answer. */
    private static CliException usage(String message) {
        return new CliException(message, CliException.USAGE);
    }

    private static Command parsePomConvert(String[] args, int from) {
        PomConverter.Target target = null;
        boolean check = false;
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case "--to" -> {
                    String value = next(it, "--to");
                    target = PomConverter.Target.of(value).orElseThrow(() -> new CliException(
                            "Option --to expects parentless or parent, got: " + value));
                }
                case CHECK -> check = true;
                default -> unknownOpt(arg, "pom convert");
            }
        }
        if (target == null) {
            throw new CliException("'pom convert' requires --to <parentless|parent>.");
        }
        return new Command.PomConvert(target, check);
    }

    private static Command parsePomUpgrade(String[] args, int from) {
        String to = null;
        boolean check = false;
        boolean release = false;
        boolean snapshot = false;
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case "--to" -> to = next(it, "--to");
                case CHECK -> check = true;
                case RELEASE_OPTION -> release = true;
                case SNAPSHOT_OPTION -> snapshot = true;
                default -> unknownOpt(arg, "pom upgrade");
            }
        }
        if ((release ? 1 : 0) + (snapshot ? 1 : 0) + (to != null ? 1 : 0) > 1) {
            throw new CliException("'pom upgrade' takes one of --to <version>, --release or --snapshot.");
        }
        return new Command.PomUpgrade(to, UpdatePlan.Channel.of(release, snapshot), check);
    }

    /** Java keywords and literals, which no package segment may be (JLS §3.9, §3.10). */

    private static Command.Build parseBuild(String[] args, int from) {
        BuildType type = BuildType.PACKAGE;
        boolean offline = false;
        boolean skipTests = false;
        boolean dryRun = false;
        DockerKind kind = null;
        List<String> mavenProfiles = new ArrayList<>();
        List<String> passthrough = new ArrayList<>();
        int first = from;
        // An optional leading non-flag token selects the build flavour.
        if (first < args.length && !args[first].startsWith("-")) {
            try {
                type = BuildType.fromToken(args[first]);
            } catch (IllegalArgumentException e) {
                throw new CliException(e.getMessage());
            }
            first++;
        }
        Iterator<String> it = tokens(args, first);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case OFFLINE, "-o"     -> offline   = true;
                case "--skip-tests"    -> skipTests = true;
                case DRY_RUN       -> dryRun    = true;
                case KIND              -> {
                    String value = next(it, KIND);
                    kind = DockerKind.of(value).orElseThrow(() -> new CliException(
                            "Option --kind expects jlink or jdk, got: " + value));
                }
                case MAVEN_PROFILE     -> mavenProfiles.addAll(mavenProfiles(it));
                case PASS_THROUGH      -> it.forEachRemaining(passthrough::add);
                default                -> unknownOpt(arg, BUILD);
            }
        }
        if (kind != null && type != BuildType.DOCKER) {
            throw new CliException("Option --kind applies to vidocq build docker only.");
        }
        return new Command.Build(type, kind == null ? DockerKind.JLINK : kind, offline, skipTests, dryRun,
                List.copyOf(mavenProfiles), List.copyOf(passthrough));
    }

    private static Command.Clean parseClean(String[] args, int from) {
        boolean offline = false;
        boolean dryRun = false;
        List<String> mavenProfiles = new ArrayList<>();
        List<String> passthrough = new ArrayList<>();
        Iterator<String> it = tokens(args, from);
        while (it.hasNext()) {
            String arg = it.next();
            switch (arg) {
                case OFFLINE, "-o"     -> offline = true;
                case DRY_RUN       -> dryRun  = true;
                case MAVEN_PROFILE     -> mavenProfiles.addAll(mavenProfiles(it));
                case PASS_THROUGH      -> it.forEachRemaining(passthrough::add);
                default                -> unknownOpt(arg, CLEAN);
            }
        }
        return new Command.Clean(offline, dryRun, List.copyOf(mavenProfiles), List.copyOf(passthrough));
    }

    private static List<String> rest(String[] args, int from) {
        return new ArrayList<>(Arrays.asList(args).subList(from, args.length));
    }

    private static Command parseConfig(String[] args, int from) {
        if (from >= args.length) {
            throw new CliException("'config' requires a sub-command: get, set, or list.");
        }
        return switch (args[from]) {
            case "get" -> {
                if (from + 1 >= args.length) throw new CliException("'config get' requires a <key>.");
                yield new Command.Config.Get(args[from + 1]);
            }
            case "set" -> {
                if (from + 2 >= args.length) {
                    throw new CliException("'config set' requires a <key> and a <value>.");
                }
                yield new Command.Config.Set(args[from + 1], args[from + 2]);
            }
            case "list", "ls" -> new Command.Config.Listing();
            default -> throw new CliException(
                    "Unknown config sub-command '" + args[from] + "'. Available: get, set, list.");
        };
    }

    private static Command.Update parseUpdate(String[] args, int from) {
        boolean check = false;
        boolean release = false;
        boolean snapshot = false;
        for (String arg : Arrays.asList(args).subList(from, args.length)) {
            switch (arg) {
                case CHECK -> check = true;
                case RELEASE_OPTION -> release = true;
                case SNAPSHOT_OPTION -> snapshot = true;
                default -> unknownOpt(arg, UPDATE);
            }
        }
        if (release && snapshot) {
            throw new CliException("'update' takes --release or --snapshot, not both.");
        }
        return new Command.Update(check, UpdatePlan.Channel.of(release, snapshot));
    }

    private static Command parseCompletion(String[] args, int from) {
        if (from >= args.length) {
            throw new CliException("'completion' requires a shell: "
                    + String.join(", ", Shell.tokens()) + ", or install / uninstall.");
        }
        try {
            if (args[from].equals("install") || args[from].equals("uninstall")) {
                if (from + 2 < args.length) {
                    unknownOpt(args[from + 2], "completion " + args[from]);
                }
                Shell shell = from + 1 < args.length ? Shell.fromToken(args[from + 1]) : null;
                return new Command.CompletionSetup(shell, args[from].equals("install"));
            }
            return new Command.Completion(Shell.fromToken(args[from]));
        } catch (IllegalArgumentException e) {
            throw new CliException(e.getMessage());
        }
    }

    private static Command parseExtension(String[] args, int from) {
        if (from >= args.length) return Command.Extension.Listing.defaults();
        return switch (args[from]) {
            case "list", "ls"   -> parseExtensionList(args, from + 1);
            case "add"          -> parseExtensionIds(args, from + 1, true);
            case "remove", "rm" -> parseExtensionIds(args, from + 1, false);
            default -> throw new CliException(
                    "Unknown extension sub-command '" + args[from] + "'. Available: list, add, remove.");
        };
    }

    private static Command.Extension.Listing parseExtensionList(String[] args, int from) {
        boolean installed = true;
        boolean available = false;
        boolean refresh = false;
        for (int i = from; i < args.length; i++) {
            switch (args[i]) {
                case "--installed" -> installed = true;
                case "--refresh"   -> refresh = true;
                case "--available" -> { available = true; installed = false; }
                case "--all"       -> { installed = true; available = true; }
                default            -> unknownOpt(args[i], "extension list");
            }
        }
        return new Command.Extension.Listing(installed, available, refresh);
    }

    private static Command parseExtensionIds(String[] args, int from, boolean add) {
        List<String> ids = new ArrayList<>();
        for (int i = from; i < args.length; i++) {
            if (args[i].startsWith("-")) unknownOpt(args[i], add ? "extension add" : "extension remove");
            ids.addAll(splitIds(args[i]));
        }
        if (ids.isEmpty()) throw new CliException(
                (add ? "'extension add'" : "'extension remove'") + " requires at least one extension id.");
        return add ? new Command.Extension.Add(List.copyOf(ids))
                   : new Command.Extension.Remove(List.copyOf(ids));
    }

    /** The ids of one value, comma-separated as {@code -Dextensions=} reads them; at least one. */
    private static List<String> splitIds(String value) {
        List<String> ids = KnownExtensions.splitIds(value);
        if (ids.isEmpty()) {
            throw new CliException("Expected an extension id, got: '" + value + "'");
        }
        return ids;
    }

    // -------------------------------------------------------------------------
    // Help text
    // -------------------------------------------------------------------------

    static void printHelp(String topic) {
        if (topic != null) { printTopicHelp(topicOf(topic)); return; }

        CliOutput.println(CliOutput.bold("Vidocq CLI " + Version.cliDisplay()));
        CliOutput.println();
        CliOutput.println("Usage: " + CliOutput.cyan("vidocq") + " <command> [options]");
        CliOutput.println();
        CliOutput.println(CliOutput.bold("Commands:"));
        cmd("version",          "Print the CLI and runtime version.");
        cmd("info",             "Display runtime, JVM, and extension information.");
        cmd(RUN,                "Build and run the project's application (mvn vidocq:run).");
        cmd("dev",              "Run the project in dev mode with live reload (mvn vidocq:dev).");
        cmd("test",             "Run the tests on every change, without the application (mvn vidocq:test).");
        cmd("idea",             "Write the IntelliJ run configurations into .run/ (mvn vidocq:idea).");
        cmd(VSCODE,             "Write the VS Code settings, tasks and debug into .vscode/ (mvn vidocq:vscode).");
        cmd(ECLIPSE,            "Write the Eclipse run and debug configurations into .eclipse/ (mvn vidocq:eclipse).");
        cmd(DOCTOR,           "Run environment & project health checks.");
        cmd(CREATE,           "Scaffold a new Vidocq Maven application.");
        cmd("build [type]",     "Build/package the project (package, jlink, jpackage, docker).");
        cmd(CLEAN,            "Remove build output (mvn clean).");
        cmd("extension list",   "List installed (and optionally available) extensions.");
        cmd("extension add",    "Add extensions to the current project's pom.xml.");
        cmd("extension remove", "Remove extensions from the current project's pom.xml.");
        cmd("pom convert --to <parentless|parent>", "Convert the pom to the style without vidocq-runtime-parent, or back.");
        cmd("pom upgrade [--to <version>|--release|--snapshot] [--check]",
                "Move the pom to another Vidocq version (default: the latest of its channel).");
        cmd("migrate analyze [<dir>] [--from <source>] [--fail-on-blockers]",
                "Report what moves to Vidocq from Spring Boot, Quarkus or a Jakarta EE server.");
        cmd("config get|set|list", "Read or write keys in vidocq.properties.");
        cmd("update [--check] [--release|--snapshot]", "Update the CLI: latest release, or latest SNAPSHOT build.");
        cmd("completion bash|zsh", "Print a shell completion script.");
        cmd("completion install",  "Enable completion in your shell's rc file (uninstall to undo).");
        cmd("help [command]",   "Show detailed help for a specific command.");
        printPluginCommands();
        CliOutput.println();
        CliOutput.println(CliOutput.dim("Run 'vidocq help <command>' for per-command options."));
    }

    private static void printTopicHelp(String topic) {
        switch (topic) {
            case RUN -> {
                topic(RUN, "Build and run the application",
                        "Runs 'mvn vidocq:run' in the project (./mvnw when present): compiles it and",
                        "starts it with its dependencies and extensions on the module path.",
                        "'vidocq start', its name up to 0.4.0, still works and says it is deprecated.");
                options(ShortOptions.label(RUN, PORT) + " <n>", "HTTP listening port, over the project's own setting",
                        ShortOptions.label(RUN, CONFIG_OPTION) + FILE_VALUE,
                        "Path to an external vidocq.properties file",
                        HTTPS_PORT + " <n>", HTTPS_PORT_HELP,
                        TLS_CERT + FILE_VALUE, TLS_CERT_HELP,
                        TLS_KEY + FILE_VALUE, TLS_KEY_HELP,
                        DEBUG,             "Open a debug agent on port 5005",
                        MAVEN_PROFILE_NAME, MAVEN_PROFILE_HELP);
            }
            case "dev" -> {
                topic("dev", "Development mode",
                        "Runs 'mvn process-classes vidocq:dev' in the project (./mvnw when present):",
                        "the application starts with its dependencies and extensions, the dev console",
                        "and the debug agent (port 5005), and restarts on every source change.",
                        "The tests start paused: r then Enter, or Run all tests in the dev console, starts",
                        "them; vidocq.dev.continuousTesting=true runs them from the start, false never.");
                options(ShortOptions.label("dev", PORT) + " <n>", "HTTP listening port, over the project's own setting",
                        ShortOptions.label("dev", PROFILE_OPTION) + " <name>",
                        "Vidocq config profile to activate (default: dev), not a Maven one",
                        HTTPS_PORT + " <n>", HTTPS_PORT_HELP,
                        TLS_CERT + FILE_VALUE, TLS_CERT_HELP,
                        TLS_KEY + FILE_VALUE, TLS_KEY_HELP,
                        HTTPS_SELF_SIGNED, "Serve HTTPS with a self-signed certificate for localhost, generated"
                                + " in target/vidocq-dev/tls (browsers warn)",
                        DEBUG,              "Force the debug agent on (it is on by default in dev)",
                        MAVEN_PROFILE_NAME, MAVEN_PROFILE_HELP);
            }
            case "test" -> {
                topic("test", "Continuous testing",
                        "Runs 'mvn process-classes vidocq:test' in the project (./mvnw when present):",
                        "every test, then again on each change of the main or test sources, without",
                        "the application.",
                        "Keys: r runs every test, f the failed ones, q quits.");
                options(ONCE, "Run every test once and exit, with status 1 when one fails (for CI and scripts)",
                        MAVEN_PROFILE_NAME, MAVEN_PROFILE_HELP);
            }
            case "idea" -> {
                topic("idea", "IntelliJ run configurations (experimental)",
                        "Runs 'mvn vidocq:idea' in the project (./mvnw when present): one dev, run and",
                        "debug configuration per application, in .run/, never .idea/.");
                options(CHECK,          "Only check that .run/ matches the poms (for CI)",
                        "--strict",     "Check, and also fail on files written or edited by hand",
                        "--kind <kind>", "maven (default) or application: an Application run of the main class");
            }
            case VSCODE -> {
                topic(VSCODE, "VS Code settings, tasks and debug",
                        "Runs 'mvn vidocq:vscode' in the project (./mvnw when present): .vscode/settings.json",
                        "runs the Java extension's language server on Java 25, tasks.json runs vidocq dev, run",
                        "and test, launch.json attaches the debugger to vidocq dev. A file it did not write is",
                        "left alone. The extension compiles an application of one module into target-ide/.");
                options(CHECK, "Only check that .vscode/ is up to date (for CI)");
            }
            case ECLIPSE -> {
                topic(ECLIPSE, "Eclipse run and debug configurations",
                        "Runs 'mvn vidocq:eclipse' in the project (./mvnw when present): .eclipse/ gets, per",
                        "application, Maven builds of vidocq dev, run and test and a debug attach to vidocq dev,",
                        "listed under Run Configurations. A file it did not write is left alone.");
                options(CHECK, "Only check that .eclipse/ is up to date (for CI)");
            }
            case DOCTOR -> {
                topic(DOCTOR, "Environment & project health checks",
                        "Checks the machine (Java version, JAVA_HOME, Maven wrapper) and the",
                        "project (codegen bundles, Vauban indexer, module-info.java directives,",
                        "Maven version, HTTP port) and prints a report. Exits non-zero if any",
                        "check fails. 'mvn vidocq:doctor' runs the same checks (-Dvidocq.doctor.fix,",
                        "-Dvidocq.doctor.verbose).");
                options("--fix",         "First repair what it can: codegen paths, module-info.java, the wrapper",
                        ShortOptions.label(DOCTOR, "--verbose"),
                        "Print extra details (per-status summary, minimum Java version)");
            }
            case CREATE -> {
                CliOutput.println(CliOutput.bold("vidocq create") + " — Scaffold a new Vidocq project");
                CliOutput.println();
                CliOutput.println("Writes the project 'mvn vidocq:create' writes, with the same code. Without --name,");
                CliOutput.println("on a console, it asks for the name, the group id and the extensions.");
                CliOutput.println();
                CliOutput.println(OPTIONS);
                opt(ShortOptions.label(CREATE, NAME_OPTION) + " <name>",
                        "Project / artifact name (asked on a console when left out)");
                opt(ShortOptions.label(CREATE, GROUP_ID_OPTION) + " <groupId>",
                        "Maven groupId            (default: io.example)");
                opt("--package <pkg>",            "Root Java package        (default: <groupId>.<name>)");
                opt(ShortOptions.label(CREATE, EXTENSION_OPTION) + " <id>",
                        "Extension to enable, repeatable or comma-separated");
                opt("--vidocq-version <version>", "Vidocq version the project builds on (default: the CLI's runtime");
                opt("",                           "version); a SNAPSHOT adds the Vidocq snapshot repositories to the pom");
                opt("--parent-version <version>", "The same option, as it was named until 0.4.0");
                opt("--with-parent",              "Inherit vidocq-runtime-parent instead of importing the BOM and loading");
                opt("",                           "the plugin as a build extension (the default from 0.4.0)");
                opt("--main",                     "Also write an @VidocqMain trampoline (default: none, the runtime");
                opt("",                           "boots the app) — for an IDE Run or a VidocqApp");
                opt("--open-module",              "Declare an open module: every package open to reflection, so no");
                opt("",                           "opens line is ever needed (an application, not a library)");
                CliOutput.println();
                CliOutput.println("Example:");
                CliOutput.println("  " + CliOutput.cyan(
                        "vidocq create --name my-api -g com.acme -x rest-cassini -x health-knock"));
            }
            case BUILD -> {
                CliOutput.println(CliOutput.bold("vidocq build") + " — Build & package the project");
                CliOutput.println();
                CliOutput.println("Wraps the Vidocq Maven plugin. With no type it runs the package");
                CliOutput.println("lifecycle phase; a type layers the matching plugin goal on top.");
                CliOutput.println();
                CliOutput.println("Types:");
                cmd("package  (default)", "Standalone distribution ZIP (mvn package)");
                cmd("jlink",              "Self-contained jlink runtime image (vidocq:jlink)");
                cmd("jpackage",           "Native installer / app-image (vidocq:jpackage)");
                cmd("docker",             "Docker image of the jlink image, or of the distribution (vidocq:docker)");
                CliOutput.println();
                CliOutput.println(OPTIONS);
                opt(ShortOptions.label(BUILD, OFFLINE), "Run Maven offline (-o)");
                opt("--skip-tests",   "Skip tests (-DskipTests)");
                opt(DRY_RUN,      "Print the Maven command without running it");
                opt("--kind <jlink|jdk>", "docker only: the jlink image (default), or the distribution on a JDK");
                opt(MAVEN_PROFILE_NAME, MAVEN_PROFILE_HELP);
                opt(PASS_THROUGH_NAME, PASS_THROUGH_HELP);
                CliOutput.println();
                CliOutput.println(EXAMPLES);
                CliOutput.println("  " + CliOutput.cyan("vidocq build jlink --skip-tests"));
                CliOutput.println("  " + CliOutput.cyan("vidocq build jlink --maven-profile jlink -- -X"));
            }
            case CLEAN -> {
                CliOutput.println(CliOutput.bold("vidocq clean") + " — Remove build output");
                CliOutput.println();
                CliOutput.println("Runs 'mvn clean' in the current project.");
                CliOutput.println();
                CliOutput.println(OPTIONS);
                opt(ShortOptions.label(CLEAN, OFFLINE), "Run Maven offline (-o)");
                opt(DRY_RUN,     "Print the Maven command without running it");
                opt(MAVEN_PROFILE_NAME, MAVEN_PROFILE_HELP);
                opt(PASS_THROUGH_NAME, PASS_THROUGH_HELP);
            }
            case POM -> {
                topic("pom upgrade", "Move the pom to another Vidocq version",
                        "Finds where the pom carries the Vidocq version (the vidocq.version property, the version of",
                        "vidocq-runtime-parent, or the literal versions of a pom written before 0.4.0), prints the diff",
                        "and writes it. Versions that disagree are reported, never aligned. With no option the pom",
                        "follows its channel: the latest release, or the latest SNAPSHOT line for a SNAPSHOT.");
                options("--to <version>", "Move to exactly this version",
                        RELEASE_OPTION,    "Move to the latest release of Maven Central",
                        SNAPSHOT_OPTION,   "Move to the latest SNAPSHOT line (adds the snapshot repositories)",
                        CHECK,             "Report only: exit 1 when an upgrade is available, 0 otherwise");
                CliOutput.println();
                topic("pom convert", "Convert the pom from one style to the other",
                        "A Vidocq application either inherits vidocq-runtime-parent, or imports",
                        "vidocq-runtime-bom and loads vidocq-runtime-maven-plugin as a build extension,",
                        "which gives the build what the parent carried (the default from 0.4.0).",
                        "The conversion keeps everything else of the pom and prints the diff first.");
                options("--to <parentless|parent>", "The style to convert to (required)",
                        CHECK,                       "Report only: exit 1 when a conversion is needed, 0 otherwise");
            }
            case MIGRATE -> {
                topic(MIGRATE_ANALYZE, "What moves to Vidocq from another runtime",
                        "Reads the project in <dir> (the current directory by default), from its sources and without",
                        "a build, and reports what moves as it is (SAME), what needs a change (CHANGE) and what has no",
                        "Vidocq counterpart yet (NONE_YET, the blockers), with the file and the line, then what it",
                        "could not read and what the mapping table does not cover. It changes nothing in the project.",
                        "'mvn vidocq:migrate-analyze' runs the same analysis (-Dvidocq.migrate.directory,",
                        "-Dvidocq.migrate.from, -Dvidocq.migrate.failOnBlockers).");
                options(FROM + " <source>", "Where the project comes from: " + String.join(", ", MigrationTable.sources())
                                + " (default: found in the project)",
                        FAIL_ON_BLOCKERS, "Exit with 1 when the report has a blocker (default: the report alone)");
                CliOutput.println();
                CliOutput.println("Exit status: 0 the analysis is done, 1 a blocker was found and " + FAIL_ON_BLOCKERS
                        + " was given,");
                CliOutput.println("             2 the command line cannot be followed (unknown option or source, a project");
                CliOutput.println("             that is ambiguous or that nothing identifies, not a directory).");
                CliOutput.println();
                CliOutput.println(EXAMPLES);
                CliOutput.println("  " + CliOutput.cyan("vidocq migrate analyze"));
                CliOutput.println("  " + CliOutput.cyan("vidocq migrate analyze ../legacy --from open-liberty --fail-on-blockers"));
            }
            case EXTENSION -> {
                CliOutput.println(CliOutput.bold("vidocq extension") + " — Manage extensions");
                CliOutput.println();
                CliOutput.println("Sub-commands:");
                cmd("list [--installed|--available|--all] [--refresh]", "List extensions");
                cmd("add <id...>",                          "Add extensions to the project's pom.xml (mvn vidocq:add-extension)");
                cmd("remove <id...>",                       "Remove extensions from the project's pom.xml (mvn vidocq:remove-extension)");
                CliOutput.println();
                CliOutput.println("Ids name the function, then the codename (e.g. " + CliOutput.cyan("health-knock")
                        + "); the function alone does when");
                CliOutput.println("one id starts with it (" + CliOutput.cyan("health") + "). An extension outside the"
                        + " catalog is " + CliOutput.cyan("groupId:artifactId") + ".");
                CliOutput.println("The ids up to 0.4.0 (" + CliOutput.cyan("knock-health") + ") still work.");
                CliOutput.println();
                CliOutput.println(EXAMPLES);
                CliOutput.println("  " + CliOutput.cyan("vidocq extension list --available"));
                CliOutput.println("  " + CliOutput.cyan("vidocq extension add rest-cassini health-knock"));
            }
            case CONFIG -> {
                CliOutput.println(CliOutput.bold("vidocq config") + " — Read & write vidocq.properties");
                CliOutput.println();
                CliOutput.println("Operates on the project's vidocq.properties (project root or");
                CliOutput.println("src/main/resources). 'set' preserves comments and key ordering.");
                CliOutput.println();
                CliOutput.println("Sub-commands:");
                cmd("get <key>",         "Print the value bound to <key>");
                cmd("set <key> <value>", "Set (or add) <key> to <value>");
                cmd("list",              "Print every key=value pair");
                CliOutput.println();
                CliOutput.println(EXAMPLES);
                CliOutput.println("  " + CliOutput.cyan("vidocq config get vidocq.http.port"));
                CliOutput.println("  " + CliOutput.cyan("vidocq config set vidocq.http.port 9090"));
            }
            case UPDATE -> {
                CliOutput.println(CliOutput.bold("vidocq update") + " — Update the CLI itself");
                CliOutput.println();
                CliOutput.println("A release CLI moves to the latest release on Maven Central (0.3.0 → 0.4.0).");
                CliOutput.println("A SNAPSHOT CLI moves to the latest build of the highest SNAPSHOT line in the");
                CliOutput.println("Central snapshot repository. The new version is installed next to the others");
                CliOutput.println("in ~/.vidocq/cli, the 'vidocq' launcher is pointed at it, and an installed");
                CliOutput.println("completion script is regenerated.");
                CliOutput.println();
                CliOutput.println("--release and --snapshot switch channel whatever the installed one is: a");
                CliOutput.println("SNAPSHOT CLI moves to the latest release, a release CLI to the latest SNAPSHOT.");
                CliOutput.println();
                CliOutput.println(OPTIONS);
                CliOutput.println("  --check      Only report what would be installed");
                CliOutput.println("  --release    Switch to (or stay on) the latest release");
                CliOutput.println("  --snapshot   Switch to (or stay on) the latest SNAPSHOT build");
                CliOutput.println();
                CliOutput.println("Environment: VIDOCQ_CENTRAL, VIDOCQ_SNAPSHOTS (repository mirrors),");
                CliOutput.println("             VIDOCQ_BIN (launcher directory, default ~/.local/bin)");
            }
            case COMPLETION -> {
                CliOutput.println(CliOutput.bold("vidocq completion") + " — Shell completion scripts");
                CliOutput.println();
                CliOutput.println("Prints a completion script to stdout for the given shell, or");
                CliOutput.println("sets it up for you: 'install' writes it to ~/.vidocq/completion/ and");
                CliOutput.println("sources it from ~/.zshrc or ~/.bashrc (shell taken from $SHELL when");
                CliOutput.println("omitted); 'uninstall' removes both. Re-run 'install' after an upgrade.");
                CliOutput.println();
                CliOutput.println("Shells: " + String.join(", ", Shell.tokens()));
                CliOutput.println();
                CliOutput.println(EXAMPLES);
                CliOutput.println("  " + CliOutput.cyan("vidocq completion install"));
                CliOutput.println("  " + CliOutput.cyan("vidocq completion uninstall zsh"));
                CliOutput.println("  " + CliOutput.cyan("source <(vidocq completion bash)"));
                CliOutput.println("  " + CliOutput.cyan("vidocq completion zsh > \"${fpath[1]}/_vidocq\""));
            }
            default -> CliOutput.warning("No detailed help for '" + topic + "'. Run 'vidocq help'.");
        }
    }

    private static void cmd(String name, String desc) {
        System.out.printf("  %-30s %s%n", CliOutput.cyan(name), desc);
    }

    private static void printPluginCommands() {
        List<VidocqCliPlugin> plugins = CliPlugins.all();
        if (plugins.isEmpty()) {
            return;
        }
        CliOutput.println();
        CliOutput.println(CliOutput.bold("Plugin commands:"));
        for (VidocqCliPlugin plugin : plugins) {
            cmd(plugin.command(), plugin.description());
        }
    }

    /** The heading of a command's help, then the lines that describe it. */
    private static void topic(String command, String summary, String... description) {
        CliOutput.println(CliOutput.bold("vidocq " + command) + " — " + summary);
        CliOutput.println();
        for (String line : description) {
            CliOutput.println(line);
        }
    }

    /** The options of a command's help, as name and description pairs. */
    private static void options(String... namesAndDescriptions) {
        CliOutput.println();
        CliOutput.println(OPTIONS);
        for (int i = 0; i < namesAndDescriptions.length; i += 2) {
            opt(namesAndDescriptions[i], namesAndDescriptions[i + 1]);
        }
    }

    private static void opt(String name, String desc) {
        System.out.printf("  %-34s %s%n", CliOutput.yellow(name), desc);
    }

    // -------------------------------------------------------------------------
    // Utilities
    // -------------------------------------------------------------------------

    /** The arguments from index {@code from} on, consumed one by one (an option may take the next one as value). */
    private static Iterator<String> tokens(String[] args, int from) {
        return Arrays.asList(args).subList(from, args.length).iterator();
    }

    private static int parseInt(String raw, String opt) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException _) {
            throw new CliException("Option " + opt + " expects an integer, got: " + raw);
        }
    }

    private static void unknownOpt(String flag, String cmd) {
        throw new CliException(
                "Unknown option '" + flag + "' for '" + cmd + "'. Run 'vidocq help " + cmd.split(" ", -1)[0] + "'.");
    }
}
