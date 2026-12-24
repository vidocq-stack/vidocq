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

import io.vidocq.runtime.core.config.sources.VidocqProfileConfigSource;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.LayerConfigRelease;
import io.vidocq.runtime.spi.config.VidocqConfig;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigValue;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link VidocqConfig} as a facade over the MicroProfile {@link Config} of the application (Vidocq/vidocq#925).
 * The runtime has no configuration engine of its own, and no MicroProfile Config implementation either: it reads the
 * API, and the extension of an implementation brings one ({@code config-ravel} for Ravel). The sources, their
 * ordinals, the profiles, the property expressions, the conversions and the lists are those of MicroProfile
 * Config 3.1.
 *
 * <ul>
 *   <li>{@link #VidocqConfigImpl()} is the configuration of the application, the one
 *       {@code ConfigProvider.getConfig()} answers under the same class loader: an extension and the application read
 *       the same values. Its sources are the MicroProfile ones (system properties 400, environment 300,
 *       {@code META-INF/microprofile-config.properties} 100), those of the runtime (the properties of the boot 450,
 *       the external {@code vidocq.properties} 250, {@code vidocq.properties} 105, {@code application.properties} 100)
 *       and every {@code org.eclipse.microprofile.config.spi.ConfigSource} of the application.</li>
 *   <li>{@link #VidocqConfigImpl(List)} is a configuration of the given sources and no other, for a test or a tool.</li>
 * </ul>
 *
 * <p>The active profile is {@value #PROFILE_KEY}, else {@value #MP_PROFILE_KEY}: {@link VidocqProfileConfigSource}
 * hands the first to MicroProfile Config as the second.</p>
 *
 * <p>What the facade adds: {@link Path} as a type, which MicroProfile Config does not convert, and failures that name
 * the key and never the value, which may be a password (BUG-20261205-14, BUG-20261216-09).</p>
 */
public final class VidocqConfigImpl implements VidocqConfig {

    /** The key that names the active profile; it wins over {@value #MP_PROFILE_KEY}. */
    public static final String PROFILE_KEY = "vidocq.profile";
    /** The MicroProfile Config key that names the active profile when {@value #PROFILE_KEY} has no value. */
    public static final String MP_PROFILE_KEY = "mp.config.profile";

    /** What the name of a source that Ravel made of another one, for the active profile, starts with. */
    private static final String PROFILED_SOURCE = "ProfiledConfigSource[";
    /** The key an expression names: <code>${key}</code>, <code>${key:default}</code>. */
    private static final Pattern EXPRESSION_KEY = Pattern.compile("\\$\\{([^${}:]+)");
    /** How deep {@link #invalid} looks for the failure of a converter in a chain of causes. */
    private static final int MAX_CAUSE_DEPTH = 8;

    private final Config config;
    /** The {@code vidocq.*} keys asked for so far; {@code null} once {@link #endRecordOfLookups()} took them. */
    private final AtomicReference<Set<String>> lookups = new AtomicReference<>(ConcurrentHashMap.newKeySet());
    /** The {@code vidocq.*} keys asked for while a source held them empty, each with the name of that source. */
    private final Map<String, String> emptyValues = new ConcurrentHashMap<>();

    /**
     * The configuration of the application: the one MicroProfile Config holds for the context class loader, built at
     * the first call and kept until {@link #release(ClassLoader)}.
     */
    public VidocqConfigImpl() {
        this(resolver().getConfig(contextLoader()));
    }

    /**
     * A configuration of {@code sources} alone: no system property, no environment variable, no file and no source
     * of the class path. A source that holds {@value #PROFILE_KEY} sets the profile, as in an application.
     */
    public VidocqConfigImpl(List<ConfigSource> sources) {
        this(build(sources));
    }

    private VidocqConfigImpl(Config config) {
        this.config = config;
    }

    /**
     * Takes the configuration of an application out of MicroProfile Config's registry when the application stops.
     * The registry lives as long as the JVM, so without it each reload of {@code vidocq:dev} kept a stopped layer
     * reachable, and a second boot of the same JVM read the files of the first.
     *
     * <p>The extension of the implementation releases, when it provides a {@link LayerConfigRelease}: the
     * configuration of {@code loader} and of every class loader built on it, which the container reads its
     * configuration under. Without one, the configuration of {@code loader} alone is released, in the standard way.</p>
     *
     * @param loader the class loader the application booted under; {@code null} releases nothing
     */
    public static void release(ClassLoader loader) {
        if (loader != null) {
            release(loader, ServiceLoader.load(LayerConfigRelease.class, loader));
        }
    }

    /** {@link #release(ClassLoader)} with the given releases instead of those the {@link ServiceLoader} finds. */
    static void release(ClassLoader loader, Iterable<LayerConfigRelease> releases) {
        if (loader == null) {
            return;
        }
        boolean released = false;
        for (LayerConfigRelease release : releases) {
            release.release(loader);
            released = true;
        }
        if (!released) {
            ConfigProviderResolver resolver = resolver();
            resolver.releaseConfig(resolver.getConfig(loader));
        }
    }

    /** The MicroProfile Config implementation of the application, which an extension brings. */
    private static ConfigProviderResolver resolver() {
        return resolver(ConfigProviderResolver::instance);
    }

    /**
     * {@link #resolver()} from the given lookup: the runtime has the API alone, so an application without the
     * extension of an implementation is told which one to add.
     */
    static ConfigProviderResolver resolver(Supplier<ConfigProviderResolver> lookup) {
        try {
            return lookup.get();
        } catch (IllegalStateException none) {
            throw new IllegalStateException(
                    "No MicroProfile Config implementation: Vidocq reads its configuration through MicroProfile Config."
                            + " Add the config-ravel extension (vidocq extension add config-ravel),"
                            + " or the extension of another implementation",
                    none);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException when an expression is circular or has no closing brace; the message names the
     *         key, never the value
     */
    @Override
    public Optional<String> getValue(String key) {
        recordLookup(key);
        try {
            return config.getOptionalValue(key, String.class);
        } catch (IllegalArgumentException e) {
            // cause dropped on purpose: its message quotes the value
            throw new IllegalArgumentException("The property expression of " + key + " cannot be expanded: "
                    + (String.valueOf(e.getMessage()).startsWith("Circular") ? "it comes back to a key it expands"
                            : "a ${ has no closing brace"));
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException when MicroProfile Config has no converter for {@code type}, the value is
     *         not of it, or its expression cannot be expanded: the message names the key, never the value
     */
    @Override
    public <T> Optional<T> getValue(String key, Class<T> type) {
        if (type == String.class) {
            return getValue(key).map(type::cast);
        }
        recordLookup(key);
        try {
            if (type == Path.class) {
                return config.getOptionalValue(key, String.class).map(Path::of).map(type::cast);
            }
            return config.getOptionalValue(key, type);
        } catch (RuntimeException e) {
            // cause dropped on purpose: its message quotes the value
            throw unreadable(key, type.getSimpleName(), type, e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Split as MicroProfile Config splits an array: an empty item is dropped, {@code a,,b,} is {@code [a, b]}.</p>
     *
     * @throws IllegalArgumentException as {@link #getValue(String, Class)}, for any item of the list
     */
    @Override
    public <T> List<T> getValues(String key, Class<T> elementType) {
        recordLookup(key);
        try {
            if (elementType == Path.class) {
                return config.getOptionalValues(key, String.class).orElseGet(List::of).stream()
                        .map(Path::of).map(elementType::cast).toList();
            }
            return config.getOptionalValues(key, elementType).orElseGet(List::of);
        } catch (RuntimeException e) {
            // cause dropped on purpose: its message quotes the value
            throw unreadable(key, "list of " + elementType.getSimpleName(), elementType, e);
        }
    }

    @Override
    public Iterable<String> getPropertyNames() {
        return config.getPropertyNames();
    }

    /**
     * {@inheritDoc} Each one is a read-only view of a MicroProfile source. Under a profile Ravel reads each source
     * through a twin that answers its {@code %<profile>.} keys, one ordinal higher: the twins are left out, so that a
     * source is listed once, under its own name and ordinal.
     */
    @Override
    public Iterable<ConfigSource> getConfigSources() {
        List<ConfigSource> views = new ArrayList<>();
        for (org.eclipse.microprofile.config.spi.ConfigSource source : config.getConfigSources()) {
            if (!source.getName().startsWith(PROFILED_SOURCE)) {
                views.add(new SourceView(source));
            }
        }
        return views;
    }

    /** {@inheritDoc} Read as the sources hold it, not under the profile it names. */
    @Override
    public Optional<String> activeProfile() {
        for (org.eclipse.microprofile.config.spi.ConfigSource source : config.getConfigSources()) {
            String profile = source.getName().startsWith(PROFILED_SOURCE) ? null : source.getValue(MP_PROFILE_KEY);
            if (profile != null) {
                return Optional.of(profile.strip()).filter(name -> !name.isEmpty());
            }
        }
        return Optional.empty();
    }

    /**
     * The {@code vidocq.*} keys asked for since this configuration exists, whether they have a value or not, and the
     * environment variables their expressions name; from here on nothing is recorded. The audit of the boot calls it
     * once every extension started.
     *
     * @return the keys, empty at the second call
     */
    public Set<String> endRecordOfLookups() {
        Set<String> recorded = lookups.getAndSet(null);
        return recorded == null ? Set.of() : Set.copyOf(recorded);
    }

    /**
     * The {@code vidocq.*} keys asked for, until {@link #endRecordOfLookups()}, while the source that answers for
     * them held an empty value. MicroProfile Config reads such a key as one that is not set: its default applies,
     * and the value of a source below is erased, without a word. The audit of the boot reports them.
     *
     * @return each key with the name of the source that holds it empty, sorted by key
     */
    public Map<String, String> emptyValuesRead() {
        return Collections.unmodifiableMap(new TreeMap<>(emptyValues));
    }

    private void recordLookup(String key) {
        Set<String> recorded = lookups.get();
        if (recorded == null) {
            return;
        }
        if (audited(key)) {
            recorded.add(key);
        }
        ConfigValue held = held(key);
        String raw = held == null ? null : held.getRawValue();
        if (raw != null && raw.isEmpty() && audited(key)) {
            emptyValues.putIfAbsent(key, String.valueOf(held.getSourceName()));
        }
        if (raw != null && raw.indexOf('$') >= 0) {
            Matcher named = EXPRESSION_KEY.matcher(raw);
            while (named.find()) {
                if (audited(named.group(1))) {
                    recorded.add(named.group(1));
                }
            }
        }
    }

    /** {@code key} as the source that answers for it holds it; {@code null} when it cannot be read. */
    private ConfigValue held(String key) {
        try {
            return config.getConfigValue(key);
        } catch (RuntimeException _) {
            // a circular or unterminated expression: the lookup that follows reports it
            return null;
        }
    }

    private static boolean audited(String key) {
        return key.startsWith("vidocq.") || key.startsWith("VIDOCQ_");
    }

    /**
     * Why a typed read of {@code key} failed: its property expression when the value cannot even be read as text,
     * else its type. Without the first, a circular expression read as an {@code Integer} was reported as a value
     * that is not a valid {@code Integer}.
     */
    private IllegalArgumentException unreadable(String key, String expected, Class<?> type,
                                                RuntimeException cause) {
        try {
            getValue(key);
        } catch (IllegalArgumentException expression) {
            return expression;
        }
        return invalid(key, expected, type, cause);
    }

    /**
     * A converter knows the value alone, and says "For input string" of it (BUG-20261205-14): the failure names the
     * key, the type, the kind of the converter's failure when it is more than an {@link IllegalArgumentException},
     * and what a value of the type looks like. Neither the value nor the converter's exception, whose message may
     * quote it, go with it: the value may be a password or a private key (BUG-20261216-09). Ravel's own converters
     * throw a plain {@link IllegalArgumentException} that keeps no cause (BUG-20261224-55).
     */
    private static IllegalArgumentException invalid(String key, String expected, Class<?> type,
                                                    RuntimeException cause) {
        // MicroProfile Config wraps the failure of a converter: the kind is the one of what it wraps, the deepest
        // getCause() is null for a cause that is itself; the bound stops a longer loop
        Throwable kind = cause;
        for (int depth = 0; depth < MAX_CAUSE_DEPTH && kind.getCause() != null; depth++) {
            kind = kind.getCause();
        }
        String named = kind.getClass() == IllegalArgumentException.class
                ? "" : " (" + kind.getClass().getSimpleName() + ")";
        return new IllegalArgumentException(key + " is not a valid " + expected + named + ": expected "
                + expected(type));
    }

    /** What a value of {@code type} looks like: a fixed text per type, which never quotes the value. */
    private static String expected(Class<?> type) {
        if (type == Integer.class || type == int.class || type == Long.class || type == long.class) {
            return "an integer within the range of " + type.getSimpleName();
        }
        if (type == Double.class || type == double.class || type == Float.class || type == float.class) {
            return "a decimal number such as 0.75";
        }
        if (type == Duration.class) {
            return "an ISO-8601 duration such as PT30S";
        }
        if (type == URI.class) {
            return "a URI such as https://example.org/path";
        }
        return "a value of type " + type.getSimpleName();
    }

    private static ClassLoader contextLoader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return loader != null ? loader : VidocqConfigImpl.class.getClassLoader();
    }

    private static Config build(List<ConfigSource> sources) {
        List<org.eclipse.microprofile.config.spi.ConfigSource> all = new ArrayList<>();
        sources.forEach(source -> all.add(new MicroProfileSource(source)));
        List<ConfigSource> ordered = new ArrayList<>(sources);
        ordered.sort(Comparator.comparingInt(ConfigSource::getOrdinal).reversed());
        VidocqProfileConfigSource profile = new VidocqProfileConfigSource(key -> ordered.stream()
                .map(source -> source.getValue(key)).filter(Objects::nonNull).findFirst().orElse(null));
        if (!profile.getPropertyNames().isEmpty()) {
            all.add(profile);
        }
        return resolver().getBuilder()
                .withSources(all.toArray(org.eclipse.microprofile.config.spi.ConfigSource[]::new))
                .build();
    }

    /** A source of the runtime's SPI, as MicroProfile Config reads one. */
    private record MicroProfileSource(ConfigSource source) implements org.eclipse.microprofile.config.spi.ConfigSource {

        @Override
        public Set<String> getPropertyNames() {
            return source.getPropertyNames();
        }

        @Override
        public String getValue(String key) {
            return source.getValue(key);
        }

        @Override
        public String getName() {
            return source.getName();
        }

        @Override
        public int getOrdinal() {
            return source.getOrdinal();
        }
    }

    /** A MicroProfile source, as {@link VidocqConfig#getConfigSources()} shows one. */
    private record SourceView(org.eclipse.microprofile.config.spi.ConfigSource source) implements ConfigSource {

        @Override
        public String getName() {
            return source.getName();
        }

        @Override
        public int getOrdinal() {
            return source.getOrdinal();
        }

        @Override
        public String getValue(String key) {
            return source.getValue(key);
        }

        @Override
        public Set<String> getPropertyNames() {
            return source.getPropertyNames();
        }
    }
}
