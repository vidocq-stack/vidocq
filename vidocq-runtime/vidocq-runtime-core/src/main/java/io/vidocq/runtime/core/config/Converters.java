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

import io.vidocq.runtime.spi.config.Converter;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Built-in converter registry for {@link io.vidocq.runtime.spi.config.VidocqConfig}.
 * <p>
 * Supported types: {@code String, Boolean, Integer, Long, Double, Float,
 * Duration, URI, Path}. Primitives are mapped to their wrappers.
 * </p>
 */
final class Converters {

    private static final Map<Class<?>, Converter<?>> BUILTIN = new HashMap<>();

    static {
        BUILTIN.put(String.class, (Converter<String>) s -> s);
        BUILTIN.put(Boolean.class, (Converter<Boolean>) Converters::parseBoolean);
        BUILTIN.put(boolean.class, (Converter<Boolean>) Converters::parseBoolean);
        BUILTIN.put(Integer.class, (Converter<Integer>) Integer::valueOf);
        BUILTIN.put(int.class, (Converter<Integer>) Integer::valueOf);
        BUILTIN.put(Long.class, (Converter<Long>) Long::valueOf);
        BUILTIN.put(long.class, (Converter<Long>) Long::valueOf);
        BUILTIN.put(Double.class, (Converter<Double>) Double::valueOf);
        BUILTIN.put(double.class, (Converter<Double>) Double::valueOf);
        BUILTIN.put(Float.class, (Converter<Float>) Float::valueOf);
        BUILTIN.put(float.class, (Converter<Float>) Float::valueOf);
        BUILTIN.put(Duration.class, (Converter<Duration>) Duration::parse);
        BUILTIN.put(URI.class, (Converter<URI>) URI::create);
        BUILTIN.put(Path.class, (Converter<Path>) Paths::get);
    }

    private Converters() {}

    @SuppressWarnings("unchecked")
    static <T> Converter<T> forType(Class<T> type) {
        Converter<?> c = BUILTIN.get(type);
        if (c == null) {
            throw new IllegalArgumentException("No converter registered for " + type.getName());
        }
        return (Converter<T>) c;
    }

    /**
     * What a value of {@code type} looks like, for the failure of a value that does not convert: a fixed text per
     * type, which never quotes the value.
     */
    static String expected(Class<?> type) {
        if (type == Boolean.class || type == boolean.class) {
            return "true, false, yes, no, y, n, on, off, 1 or 0";
        }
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

    private static Boolean parseBoolean(String s) {
        String v = s.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "true", "yes", "y", "on", "1" -> Boolean.TRUE;
            case "false", "no", "n", "off", "0", "" -> Boolean.FALSE;
            default -> throw new IllegalArgumentException("Invalid boolean");
        };
    }
}
