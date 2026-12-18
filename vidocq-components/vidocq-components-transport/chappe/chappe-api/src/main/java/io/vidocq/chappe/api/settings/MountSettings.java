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
package io.vidocq.chappe.api.settings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.StaticFileHandler;

/**
 * One mount of the settings, {@code http.mount.<name>.*}: something served under a path of a listener.
 *
 * <pre>
 * http.mount.ui.path = /
 * http.mount.ui.type = static
 * http.mount.ui.classpath = static
 * </pre>
 *
 * <p>{@code .path} declares the mount ({@code /} for the root); {@code .listener} names its listener
 * ({@value ListenerSettings#DEFAULT} by default); {@code .priority} orders it among the mounts of the listener, the
 * length of its path by default, so that {@code /api} wins over {@code /}; {@code .type} says what serves it. Chappe
 * serves the type {@value #STATIC} itself ({@link #staticFiles()}); who reads the settings serves the other types and
 * reads their keys with {@link #value(String)}.</p>
 */
public final class MountSettings {

    /** The type of a mount of static files. */
    public static final String STATIC = "static";

    static final String PREFIX = "http.mount.";
    private static final String PATH_SUFFIX = ".path";
    private static final String MOUNT = "Mount '";

    private final ChappeSettings settings;
    private final String name;
    private final String path;
    private final String listener;
    private final int priority;

    private MountSettings(ChappeSettings settings, String name, String path, String listener, int priority) {
        this.settings = settings;
        this.name = name;
        this.path = path;
        this.listener = listener;
        this.priority = priority;
    }

    /**
     * The mounts of {@code settings}, the highest priority first.
     *
     * @throws IllegalStateException    when keys of a mount are set without its {@code .path}
     * @throws IllegalArgumentException when a {@code .priority} is not a number
     */
    public static List<MountSettings> read(ChappeSettings settings) {
        // The first segment after the prefix names the mount, and its .path key declares it.
        Map<String, List<String>> keysByName = new TreeMap<>();
        for (String key : settings.keys()) {
            int dot = key.startsWith(PREFIX) ? key.indexOf('.', PREFIX.length()) : -1;
            if (dot > PREFIX.length()) {
                keysByName
                        .computeIfAbsent(key.substring(PREFIX.length(), dot), _ -> new ArrayList<>())
                        .add(key);
            }
        }
        List<MountSettings> mounts = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : keysByName.entrySet()) {
            String name = entry.getKey();
            if (!entry.getValue().contains(PREFIX + name + PATH_SUFFIX)) {
                throw undeclared(settings, name, entry.getValue());
            }
            mounts.add(of(settings, name));
        }
        mounts.sort(Comparator.comparingInt(MountSettings::priority).reversed());
        return List.copyOf(mounts);
    }

    /**
     * The mount {@code name} of {@code settings}, whether its {@code .path} is set or not.
     *
     * @throws IllegalArgumentException when its {@code .priority} is not a number
     */
    public static MountSettings of(ChappeSettings settings, String name) {
        String start = PREFIX + name;
        String path = normalize(TlsMaterial.value(settings, start + PATH_SUFFIX).orElse("/"));
        String listener = TlsMaterial.value(settings, start + ".listener").orElse(ListenerSettings.DEFAULT);
        int priority = settings.value(start + ".priority")
                .map(String::trim)
                .filter(raw -> !raw.isEmpty())
                .map(raw -> number(settings.name(start + ".priority"), raw))
                .orElse(path.length());
        return new MountSettings(settings, name, path, listener, priority);
    }

    /** Its name, the segment after {@code http.mount.}. */
    public String name() {
        return name;
    }

    /** Its path without a trailing slash: {@code /api}, and the empty string for the root. */
    public String path() {
        return path;
    }

    /** The name of its listener. */
    public String listener() {
        return listener;
    }

    /** Its priority among the mounts of its listener: the highest is asked first. */
    public int priority() {
        return priority;
    }

    /** Its {@code .type}; empty when it is not set. */
    public Optional<String> type() {
        return value("type");
    }

    /**
     * The value of one of its keys.
     *
     * @param suffix the key after {@code http.mount.<name>.}, such as {@code classpath}
     */
    public Optional<String> value(String suffix) {
        return TlsMaterial.value(settings, PREFIX + name + "." + suffix);
    }

    /** The name of one of its keys where the settings are written, for a message. */
    public String keyName(String suffix) {
        return settings.name(PREFIX + name + "." + suffix);
    }

    /**
     * A key of the mount that is {@code true} or {@code false}: {@code true}, {@code yes}, {@code y}, {@code on} and
     * {@code 1} are true; {@code false}, {@code no}, {@code n}, {@code off} and {@code 0} are false, in any case.
     *
     * @param whenUnset the answer when the key is not set
     * @throws IllegalArgumentException naming the key, for any other value
     */
    public boolean flag(String suffix, boolean whenUnset) {
        Optional<String> raw = value(suffix);
        if (raw.isEmpty()) {
            return whenUnset;
        }
        return switch (raw.get().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "y", "on", "1" -> true;
            case "false", "no", "n", "off", "0" -> false;
            default ->
                throw new IllegalArgumentException(keyName(suffix) + " is true or false, got '" + raw.get() + "'");
        };
    }

    /**
     * The handler of a mount of type {@value #STATIC}: the files of {@code .classpath}, a directory of the class
     * path, or of {@code .filesystem}, a directory, one of the two; {@code .index} (default {@code index.html}),
     * {@code .clean-urls}, {@code .cache-control} and {@code .cache-in-memory} as {@link StaticFileHandler} takes
     * them.
     *
     * @throws IllegalStateException    when both of {@code .classpath} and {@code .filesystem} are set, or neither
     * @throws IllegalArgumentException when a flag is neither true nor false
     */
    public Handler staticFiles() {
        StaticFileHandler.Builder files = StaticFileHandler.builder()
                .indexFile(value("index").orElse("index.html"))
                .cleanUrls(flag("clean-urls", false));
        Optional<String> classpath = value("classpath");
        Optional<String> filesystem = value("filesystem");
        if (classpath.isPresent() && filesystem.isPresent()) {
            throw new IllegalStateException(MOUNT + name + "' declares both classpath and filesystem — pick one.");
        }
        if (classpath.isEmpty() && filesystem.isEmpty()) {
            throw new IllegalStateException(
                    MOUNT + name + "' (type=static) requires either " + keyName("classpath") + " or .filesystem");
        }
        classpath.ifPresent(files::addClasspath);
        filesystem.ifPresent(directory -> files.addPath(Path.of(directory)));
        value("cache-control").ifPresent(files::cacheControl);
        files.cacheInMemory(flag("cache-in-memory", false));
        return files.build();
    }

    private static int number(String key, String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException(key + " is a whole number, got '" + raw + "'");
        }
    }

    /**
     * Keys of a mount without its {@code .path} used to be ignored without a word: a mount written with a guessed
     * key served nothing.
     */
    private static IllegalStateException undeclared(ChappeSettings settings, String name, List<String> keys) {
        String path = settings.name(PREFIX + name + PATH_SUFFIX);
        return new IllegalStateException(MOUNT + name + "' has no " + path + ", the key that declares a mount, so "
                + TlsMaterial.named(settings, keys.stream().sorted().toList()) + " would be ignored. Add " + path
                + " (/ for the root). A mount name has no dot.");
    }

    private static String normalize(String raw) {
        if (raw.isEmpty() || "/".equals(raw)) {
            return "";
        }
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }
}
