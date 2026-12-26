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
package io.vidocq.runtime.cli.completion;

import io.vidocq.runtime.cli.build.BuildType;
import io.vidocq.runtime.tooling.KnownExtensions;
import io.vidocq.runtime.tooling.MigrationTable;
import io.vidocq.runtime.tooling.RegistryEntry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What {@code vidocq <TAB>} offers after each word — the single description both
 * {@link CompletionScripts} turn into a bash and a zsh script, and that
 * {@link #candidates(List)} answers in Java so it can be tested against {@link io.vidocq.runtime.cli.CliParser}.
 *
 * <p>A context is the command, plus the sub-command for the commands that have some
 * ({@code extension list}). A word starting with {@code @} is computed by the script when
 * completing, without starting a JVM: {@link #FILES}, {@link #CONFIG_KEYS},
 * {@link #POM_EXTENSIONS}.</p>
 *
 * <p>The options are offered by their long form; the {@link ShortOptions short aliases} join them only when the
 * word being completed is a single dash or starts with one ({@code -}, {@code -x}), so the usual list does not
 * double.</p>
 */
public final class CompletionSpec {

    /** Paths, completed by the shell. */
    public static final String FILES = "@files";
    /** Keys of the project's {@code vidocq.properties}. */
    public static final String CONFIG_KEYS = "@config-keys";
    /** Extension ids the project's {@code pom.xml} declares. */
    public static final String POM_EXTENSIONS = "@pom-extensions";
    /**
     * Catalog ids not yet in the project: neither declared by {@code pom.xml} nor already
     * typed on the line. Expanded inside {@code _vidocq_spec}, which has the typed words.
     */
    public static final String ADDABLE_EXTENSIONS = "@addable-extensions";

    /** {@code start} is the deprecated name of {@code run} (Vidocq/vidocq#779): not offered, still completed. */
    static final Map<String, String> COMMAND_ALIASES = Map.of("ext", "extension", "start", "run");
    static final Map<String, String> SUBCOMMAND_ALIASES = Map.of("ls", "list", "rm", "remove");

    /** Commands whose first argument is a sub-command, with the sub-commands offered. */
    static final Map<String, List<String>> SUBCOMMANDS = ordered(
            "extension", List.of("list", "add", "remove"),
            "pom", List.of("convert", "upgrade"),
            "migrate", List.of("analyze"),
            "config", List.of("get", "set", "list"),
            "completion", List.of("bash", "zsh", "install", "uninstall"));

    /** Offered only as the first argument of the command, before {@link #ARGUMENTS}. */
    static final Map<String, List<String>> FIRST_ARGUMENTS = ordered(
            "build", Arrays.stream(BuildType.values()).map(BuildType::token).toList(),
            "help", CommandCatalog.COMMANDS,
            "migrate analyze", List.of(FILES),
            "config get", List.of(CONFIG_KEYS),
            "config set", List.of(CONFIG_KEYS),
            "completion install", Shell.tokens(),
            "completion uninstall", Shell.tokens());

    private static final String CHECK = "--check";
    private static final String FROM = "--from";
    private static final String PORT = "--port";
    private static final String HTTPS_PORT = "--https-port";
    private static final String TLS_CERT = "--tls-cert";
    private static final String TLS_KEY = "--tls-key";
    private static final String KIND = "--kind";
    private static final String MAVEN_PROFILE = "--maven-profile";

    /** Offered anywhere after the context. */
    static final Map<String, List<String>> ARGUMENTS = ordered(
            "run", List.of(PORT, "--config", HTTPS_PORT, TLS_CERT, TLS_KEY, "--debug", MAVEN_PROFILE),
            "dev", List.of(PORT, "--profile", HTTPS_PORT, TLS_CERT, TLS_KEY, "--https-self-signed", "--debug",
                    MAVEN_PROFILE),
            "test", List.of("--once", MAVEN_PROFILE),
            "doctor", List.of("--fix", "--verbose"),
            "idea", List.of(CHECK, "--strict", KIND),
            "vscode", List.of(CHECK),
            "eclipse", List.of(CHECK),
            "create", List.of("--name", "--group-id", "--package", "--extension", "--vidocq-version", "--with-parent",
                    "--main", "--open-module"),
            "pom convert", List.of("--to", CHECK),
            "pom upgrade", List.of("--to", "--release", "--snapshot", CHECK),
            "migrate analyze", List.of(FROM, "--fail-on-blockers"),
            "build", List.of("--offline", "--skip-tests", "--dry-run", KIND, MAVEN_PROFILE),
            "clean", List.of("--offline", "--dry-run", MAVEN_PROFILE),
            "update", List.of(CHECK, "--release", "--snapshot"),
            "extension list", List.of("--installed", "--available", "--all", "--refresh"),
            "extension add", List.of(ADDABLE_EXTENSIONS),
            "extension remove", List.of(POM_EXTENSIONS));

    /** Values offered right after an option, keyed {@code "<context> <option>"}. */
    static final Map<String, List<String>> OPTION_VALUES = withShortAliases(ordered(
            "create --extension", extensionIds(),
            "pom convert --to", List.of("parentless", "parent"),
            "idea --kind", List.of("maven", "application"),
            "migrate analyze " + FROM, MigrationTable.sources(),
            "run --config", List.of(FILES),
            "run " + TLS_CERT, List.of(FILES),
            "run " + TLS_KEY, List.of(FILES),
            "dev " + TLS_CERT, List.of(FILES),
            "dev " + TLS_KEY, List.of(FILES)));

    /** Options followed by a value — nothing is offered for a free-form one. */
    static final Set<String> VALUE_OPTIONS = withShortAliases(Set.of(
            PORT, "--config", "--profile", "--name", HTTPS_PORT, TLS_CERT, TLS_KEY,
            "--group-id", "--package", "--extension", "--vidocq-version", "--parent-version", KIND,
            "--to", FROM, MAVEN_PROFILE));

    private CompletionSpec() {}

    /** Whether {@code option} consumes the next word. */
    public static boolean takesValue(String option) {
        return VALUE_OPTIONS.contains(option);
    }

    /**
     * The words offered after {@code typed} — the words already typed after
     * {@code vidocq}, the one being completed excluded — when nothing of that word is typed yet.
     */
    public static List<String> candidates(List<String> typed) {
        return candidates(typed, "");
    }

    /**
     * The words offered after {@code typed} for the word being completed, {@code current}: the short aliases of the
     * context join the long options when {@code current} starts with a single dash. The shell keeps those that start
     * with {@code current}.
     */
    public static List<String> candidates(List<String> typed, String current) {
        if (typed.isEmpty()) {
            return CommandCatalog.COMMANDS;
        }
        String command = COMMAND_ALIASES.getOrDefault(typed.getFirst(), typed.getFirst());
        String context = command;
        int position = typed.size(); // index of the word being completed, 1 = first argument
        if (SUBCOMMANDS.containsKey(command)) {
            if (typed.size() == 1) {
                return SUBCOMMANDS.get(command);
            }
            String sub = SUBCOMMAND_ALIASES.getOrDefault(typed.get(1), typed.get(1));
            context = command + " " + sub;
            position = typed.size() - 1;
        }
        String previous = typed.getLast();
        List<String> values = OPTION_VALUES.get(context + " " + previous);
        if (values != null) {
            return values;
        }
        if (takesValue(previous)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        if (position == 1) {
            result.addAll(FIRST_ARGUMENTS.getOrDefault(context, List.of()));
        }
        result.addAll(ARGUMENTS.getOrDefault(context, List.of()));
        if (offersShortAliases(current)) {
            result.addAll(ShortOptions.of(context).keySet());
        }
        return List.copyOf(result);
    }

    /** Every context, as the words that reach it — for tests walking the whole spec. */
    public static List<List<String>> contexts() {
        List<List<String>> contexts = new ArrayList<>();
        for (String command : CommandCatalog.COMMANDS) {
            if (SUBCOMMANDS.containsKey(command)) {
                SUBCOMMANDS.get(command).forEach(sub -> contexts.add(List.of(command, sub)));
            } else {
                contexts.add(List.of(command));
            }
        }
        return contexts;
    }

    /** Whether the word being completed asks for the short aliases: {@code -} or {@code -x}, never {@code --}. */
    static boolean offersShortAliases(String current) {
        return current.startsWith("-") && !current.startsWith("--");
    }

    /** {@code values} plus, after each {@code "<context> <long>"} key, the same values for its short alias. */
    private static Map<String, List<String>> withShortAliases(Map<String, List<String>> values) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        values.forEach((key, words) -> {
            map.put(key, words);
            int space = key.lastIndexOf(' ');
            String context = key.substring(0, space);
            ShortOptions.of(context).forEach((alias, longForm) -> {
                if (longForm.equals(key.substring(space + 1))) {
                    map.put(context + " " + alias, words);
                }
            });
        });
        return Collections.unmodifiableMap(map);
    }

    /** {@code options} plus the short alias of each, in any context. */
    private static Set<String> withShortAliases(Set<String> options) {
        Set<String> set = new HashSet<>(options);
        ShortOptions.contexts().forEach(context -> ShortOptions.of(context).forEach((alias, longForm) -> {
            if (options.contains(longForm)) {
                set.add(alias);
            }
        }));
        return Set.copyOf(set);
    }

    static List<String> extensionIds() {
        return KnownExtensions.catalog().stream().map(RegistryEntry::id).toList();
    }

    private static Map<String, List<String>> ordered(Object... keysAndValues) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<String> value = (List<String>) keysAndValues[i + 1];
            map.put((String) keysAndValues[i], List.copyOf(value));
        }
        return Collections.unmodifiableMap(map);
    }
}
