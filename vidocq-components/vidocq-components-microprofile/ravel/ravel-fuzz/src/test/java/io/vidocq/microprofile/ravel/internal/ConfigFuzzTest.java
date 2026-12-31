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
package io.vidocq.microprofile.ravel.internal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

import io.vidocq.microprofile.ravel.spi.PropertiesFiles;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Whatever a configuration source holds, a lookup answers a value or nothing, or refuses it with an
 * {@link IllegalArgumentException}: never another exception, a stack or a heap that overflows.
 */
class ConfigFuzzTest {

    /** The built-in types that neither load a class nor resolve a host name. */
    private static final List<Class<?>> TYPES = List.of(Integer.class, String[].class, Boolean.class, Long.class,
            Float.class, Double.class, Short.class, Byte.class, Character.class, java.net.URI.class,
            java.net.URL.class, int[].class, Duration.class, Period.class, LocalDate.class, LocalTime.class,
            LocalDateTime.class, OffsetTime.class, OffsetDateTime.class, ZonedDateTime.class, Instant.class,
            OptionalInt.class, OptionalLong.class, OptionalDouble.class, Thread.State.class, StringBuilder.class);

    @DictionaryEntries({"=", ":", "\\", "\\u", "${", "}", "%dev.", "config_ordinal", "mp.config.profile", ","})
    @FuzzTest
    void propertiesFile(byte[] input) throws IOException {
        Properties properties = new Properties();
        try {
            PropertiesFiles.load(properties, new ByteArrayInputStream(input));
        } catch (IllegalArgumentException _) {
            return; // a malformed unicode escape
        }
        Map<String, String> data = new java.util.HashMap<>();
        properties.stringPropertyNames().forEach(name -> data.put(name, properties.getProperty(name)));
        RavelConfig config = config(data);
        data.forEach((name, value) -> lookUp(config, name, data.getOrDefault("%dev." + name, value)));
    }

    @DictionaryEntries({"${", "}", ":", "\\$", "$", "a", "b", "k", "missing", "${a}", "${k}", "${b}"})
    @FuzzTest
    void expression(byte[] input) {
        String value = new String(input, UTF_8);
        lookUp(config(Map.of("k", value, "a", "1", "b", "${a}${a}")), "k", value);
    }

    @DictionaryEntries({"true", "1", "-", "+", ".", "P", "T", "S", "D", "Y", "M", "H", "Z", "2026-12-24", "10:15:30",
            "+01:00", "[Europe/Paris]", "http://", "file:", "NEW", ",", "\\,", "999999999999999999", "NaN", "0x"})
    @FuzzTest
    void converters(byte[] input) {
        if (input.length == 0) {
            return;
        }
        Class<?> type = TYPES.get((input[0] & 0xff) % TYPES.size());
        String value = new String(input, 1, input.length - 1, UTF_8);
        RavelConfig config = new RavelConfig(List.of(source(Map.of("k", value))), BuiltInConverters.all(), null, false);
        try {
            config.getOptionalValue("k", type);
        } catch (IllegalArgumentException | NoSuchElementException _) {
            // a value of another shape
        }
    }

    /** An expression built from parts whose expansion is known reads as that expansion (MP Config 3.1, 6.5). */
    @FuzzTest
    void expansion(FuzzedDataProvider data) {
        Map<String, String> keys = new java.util.HashMap<>();
        String[] built = part(data, keys, 0);
        keys.put("k", built[0]);
        String read = config(keys).getOptionalValue("k", String.class).orElse("");
        assertEquals(built[1], read, built[0]);
    }

    /** A piece of a value as written, and what it expands to. */
    private static String[] part(FuzzedDataProvider data, Map<String, String> keys, int depth) {
        StringBuilder written = new StringBuilder();
        StringBuilder expanded = new StringBuilder();
        int pieces = data.consumeInt(1, 3);
        for (int i = 0; i < pieces; i++) {
            int kind = depth > 3 || keys.size() > 12 ? 0 : data.consumeInt(0, 3);
            switch (kind) {
                case 1 -> { // a key that is there
                    String name = "d" + keys.size();
                    keys.put(name, "");
                    String[] value = part(data, keys, depth + 1);
                    keys.put(name, value[0]);
                    written.append("${").append(name).append('}');
                    expanded.append(value[1]);
                }
                case 2 -> { // a key that is not, with its default
                    String[] value = part(data, keys, depth + 1);
                    written.append("${missing:").append(value[0]).append('}');
                    expanded.append(value[1]);
                }
                case 3 -> {
                    written.append("\\$");
                    expanded.append('$');
                }
                default -> {
                    String literal = data.consumeString(6).replaceAll("[${}:\\\\]", "");
                    written.append(literal);
                    expanded.append(literal);
                }
            }
        }
        return new String[] {written.toString(), expanded.toString()};
    }

    /** A value written from a type reads back as that value. */
    @FuzzTest
    void roundTrip(FuzzedDataProvider data) {
        readsBack(data.consumeInt(), Integer.class);
        readsBack(data.consumeLong(), Long.class);
        readsBack(data.consumeBoolean(), Boolean.class);
        readsBack(Duration.ofSeconds(data.consumeLong(), data.consumeInt(0, 999_999_999)), Duration.class);
        readsBack(Period.of(data.consumeInt(), data.consumeInt(), data.consumeInt()), Period.class);
        readsBack(Instant.ofEpochSecond(data.consumeLong(-31_557_014_167_219_200L, 31_556_889_864_403_199L)),
                Instant.class);
    }

    private static <T> void readsBack(T value, Class<T> type) {
        RavelConfig config = new RavelConfig(List.of(source(Map.of("k", value.toString()))), BuiltInConverters.all(),
                null);
        assertEquals(value, config.getValue("k", type));
    }

    /** What is written with its commas escaped is read back element for element. */
    @DictionaryEntries({",", "\\,", "\\"})
    @FuzzTest
    void array(byte[] input) {
        List<String> elements = new ArrayList<>();
        for (String element : new String(input, UTF_8).split("\n", -1)) {
            // An element ending in a backslash cannot be told from an escaped separator (MP Config 3.1, 6.3).
            if (!element.isEmpty() && !element.endsWith("\\") && !element.contains("\\,")) {
                elements.add(element);
            }
        }
        String written = String.join(",", elements.stream().map(e -> e.replace(",", "\\,")).toList());
        assertEquals(elements, ArraySplitter.split(written));
        ArraySplitter.split(new String(input, UTF_8)).forEach(e -> assertFalse(e.isEmpty()));
    }

    private static void lookUp(RavelConfig config, String name, String written) {
        try {
            var read = config.getOptionalValue(name, String.class);
            if (written.indexOf('$') < 0) {
                assertEquals(written.isEmpty() ? null : written, read.orElse(null), name);
            }
            config.getConfigValue(name);
        } catch (IllegalArgumentException _) {
            // an expression that is not closed, or that names itself
        }
    }

    private static RavelConfig config(Map<String, String> data) {
        ConfigSource source = source(data);
        return new RavelConfig(List.of(source, new ProfiledConfigSource(source, "dev")), BuiltInConverters.all(), null);
    }

    private static ConfigSource source(Map<String, String> data) {
        return new ConfigSource() {
            @Override
            public Set<String> getPropertyNames() {
                return data.keySet();
            }

            @Override
            public String getValue(String propertyName) {
                return data.get(propertyName);
            }

            @Override
            public String getName() {
                return "fuzz";
            }
        };
    }
}
