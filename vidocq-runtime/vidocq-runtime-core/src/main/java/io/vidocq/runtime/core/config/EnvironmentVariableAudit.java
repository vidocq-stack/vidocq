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
package io.vidocq.runtime.core.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the environment variables that declare a named thing alone, a pool, a mount, the migration of a datasource, and
 * that nothing read (BUG-20261205-26).
 *
 * <p>A variable answers for the key it is asked for: {@code VIDOCQ_POOL_ORDERS_URL} for {@code vidocq.pool.orders.url}.
 * The runtime finds the names of the pools in the names of the keys, and a variable does not tell its key: the name
 * lost its case and its separators. So it needs another key to give the name, else nobody asks for the variable and the
 * pool does not exist, without a word.
 *
 * <p>The keys that hold a name are those the jars of the launch describe, {@code vidocq.pool.[<datasource>].url}, in
 * {@value #DESCRIPTIONS}. A variable whose name some key gives, configured, declared or asked for during the boot, is
 * never reported.
 */
public final class EnvironmentVariableAudit {

    /** The descriptions of the keys of a jar; {@code vidocq-runtime-config-keys} reads them whole, for the tools. */
    private static final String DESCRIPTIONS = "META-INF/vidocq/config-user-keys.properties";

    /** A key with one free name, {@code <name>} or {@code [<name>]}, then the {@code |} of what the line says of it. */
    private static final Pattern NAMED_KEY =
            Pattern.compile("(vidocq\\.[^<\\[|*]+\\.)\\[?(<[^>]+>)]?(\\.[^<\\[|*]+)\\|.*");

    private static final String VARIABLE_PREFIX = "VIDOCQ_";

    /** The keys of the tools, which the running application does not read. */
    private static final String TOOLS_PREFIX = "VIDOCQ_DEV_";

    /** A key that holds a name: {@code vidocq.pool.}, {@code <datasource>}, {@code .url}. */
    private record NamedKey(String prefix, String name, String suffix) implements Comparable<NamedKey> {

        /** The longest end first: {@code .cache-control} before {@code .control}. */
        @Override
        public int compareTo(NamedKey other) {
            int longest = Integer.compare(other.suffix.length(), suffix.length());
            return longest != 0 ? longest : (prefix + suffix).compareTo(other.prefix + other.suffix);
        }

        /** The name {@code variable} holds, as it is written there; empty when it is no variable of this key. */
        Optional<String> nameIn(String variable) {
            String start = variable(prefix);
            String end = variable(suffix);
            return variable.length() > start.length() + end.length() && variable.startsWith(start)
                    && variable.endsWith(end)
                    ? Optional.of(variable.substring(start.length(), variable.length() - end.length()))
                    : Optional.empty();
        }
    }

    private EnvironmentVariableAudit() {}

    /**
     * What to say of each variable that declares a name alone and that nothing read. No message holds a value.
     *
     * @param propertyNames the configured names, as the sources report them: a variable under its own name
     * @param known         the keys the core and the extensions declare, and those asked for during the boot
     * @param loader        sees the descriptions of the jars of the launch; read only when a variable may be one
     * @return the messages, in the order of the variables
     * @throws UncheckedIOException when a description cannot be read
     */
    public static List<String> messages(Iterable<String> propertyNames, Set<String> known, ClassLoader loader) {
        Set<String> variables = new TreeSet<>();
        Set<String> knownVariables = new TreeSet<>();
        known.forEach(key -> knownVariables.add(variable(key)));
        for (String name : propertyNames) {
            if (name != null && name.startsWith(VARIABLE_PREFIX) && !name.startsWith(TOOLS_PREFIX)) {
                variables.add(name);
            } else if (name != null) {
                knownVariables.add(variable(name));
            }
        }
        variables.removeAll(knownVariables);
        if (variables.isEmpty()) {
            return List.of();
        }
        Set<NamedKey> keys = namedKeys(loader);
        TreeMap<String, String> messages = new TreeMap<>();
        for (String variable : variables) {
            keys.stream().filter(key -> key.nameIn(variable).isPresent()).findFirst().ifPresent(key -> {
                String name = key.nameIn(variable).orElseThrow();
                String ofThatName = variable(key.prefix()) + name + "_";
                if (knownVariables.stream().noneMatch(other -> other.startsWith(ofThatName))) {
                    messages.put(variable, message(variable, key, name));
                }
            });
        }
        return List.copyOf(messages.values());
    }

    private static String message(String variable, NamedKey key, String name) {
        return "Environment variable '" + variable + "' is read by nothing and has no effect: a variable does not keep"
                + " the name that " + key.prefix() + key.name() + key.suffix() + " holds. Write " + key.prefix()
                + name.toLowerCase(Locale.ROOT) + key.suffix() + "=${" + variable
                + "} in vidocq.properties, with the name in its own case";
    }

    /** The variable a key is looked up in, in the form every source accepts. */
    private static String variable(String key) {
        StringBuilder name = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            name.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        return name.toString().toUpperCase(Locale.ROOT);
    }

    private static Set<NamedKey> namedKeys(ClassLoader loader) {
        Set<NamedKey> keys = new TreeSet<>();
        try {
            for (URL descriptions : Collections.list(loader.getResources(DESCRIPTIONS))) {
                URLConnection connection = descriptions.openConnection();
                // A cached connection keeps the jar open after a dev reload.
                connection.setUseCaches(false);
                try (var lines = new BufferedReader(
                        new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                    lines.lines().map(NAMED_KEY::matcher).filter(Matcher::matches)
                            .forEach(key -> keys.add(new NamedKey(key.group(1), key.group(2), key.group(3))));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + DESCRIPTIONS, e);
        }
        return keys;
    }
}
