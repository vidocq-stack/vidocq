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
package io.vidocq.microprofile.ravel.processor;

import io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties;
import io.vidocq.microprofile.ravel.spi.GeneratedConverters;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The code Ravel's processor generates fills {@code @ConfigProperties} classes and converts injected types the way
 * the reflective path does (MicroProfile Config 3.1 §6.4 and §5.2), with plain calls.
 */
class RavelProcessorTest {

    private static final String SETTINGS = """
            package com.example.app;

            import java.util.Optional;
            import java.util.OptionalInt;
            import org.eclipse.microprofile.config.inject.ConfigProperties;
            import org.eclipse.microprofile.config.inject.ConfigProperty;

            @ConfigProperties(prefix = "app")
            public class Settings {
                public String greeting = "hi";
                int times = 1;
                private long size;
                @ConfigProperty(name = "real-name")
                public String alias;
                @ConfigProperty(defaultValue = "7")
                public Integer fallback;
                public Optional<String> nick;
                public OptionalInt port;
                public Level level;
                public Money money;
                public static String ignored = "static";

                public long size() { return size; }
            }
            """;

    private static final String MULTI = """
            package com.example.app;

            import java.util.List;
            import java.util.Optional;
            import java.util.Set;
            import org.eclipse.microprofile.config.inject.ConfigProperties;

            @ConfigProperties
            public class Multi {
                public Optional<List<String>> names;
                public Optional<Set<Integer>> numbers;
                public Optional<Integer[]> ids;
                public Optional<int[]> counts;
                public Optional<List<Level>> levels;
            }
            """;

    private static final String DEFAULTED = """
            package com.example.app;

            import java.util.List;
            import java.util.Optional;
            import java.util.OptionalDouble;
            import java.util.OptionalInt;
            import java.util.OptionalLong;
            import org.eclipse.microprofile.config.inject.ConfigProperties;
            import org.eclipse.microprofile.config.inject.ConfigProperty;

            @ConfigProperties
            public class Defaulted {
                @ConfigProperty(defaultValue = "9")
                public Optional<Integer> maybe;
                @ConfigProperty(defaultValue = "x,y")
                public Optional<List<String>> names;
                @ConfigProperty(defaultValue = "1")
                public OptionalInt count;
                @ConfigProperty(defaultValue = "2")
                public OptionalLong size;
                @ConfigProperty(defaultValue = "2.5")
                public OptionalDouble ratio;
                @ConfigProperty(defaultValue = "")
                public Optional<String> blank;
            }
            """;

    private static final String PLAIN = """
            package com.example.app;

            import java.util.List;
            import java.util.Set;
            import org.eclipse.microprofile.config.inject.ConfigProperties;
            import org.eclipse.microprofile.config.inject.ConfigProperty;

            @ConfigProperties
            public class Plain {
                public List<String> names = List.of("initial");
                public Set<Integer> numbers;
                @ConfigProperty(defaultValue = "x,y")
                public List<String> defaulted;
            }
            """;

    private static final String TYPES = """
            package com.example.app;

            public enum Level { LOW, HIGH }
            """;

    private static final String MONEY = """
            package com.example.app;

            public final class Money {
                public final String amount;
                private Money(String amount) { this.amount = amount; }
                public static Money of(String amount) throws Exception {
                    if (amount.equals("s3cret")) throw new Exception("refused " + amount);
                    if (amount.equals("bad")) throw new IllegalStateException("bad amount");
                    return new Money(amount);
                }
            }
            """;

    private static final String CONSUMER = """
            package com.example.app;

            import org.eclipse.microprofile.config.inject.ConfigProperty;

            public class Consumer {
                @ConfigProperty(name = "timeout") java.time.Duration timeout;
                @ConfigProperty(name = "home") java.util.Optional<java.net.URI> home;
            }
            """;

    private static final String FINAL_FIELD = """
            package com.example.other;

            import org.eclipse.microprofile.config.inject.ConfigProperties;

            @ConfigProperties
            public class Frozen {
                public final String value = "fixed";
            }
            """;

    @Test
    void theGeneratedFactoryFillsTheClassUnderItsPrefix(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, SETTINGS, TYPES, MONEY)) {
            var factory = factoryOf(loader, "com.example.app.Settings");
            assertEquals("app", factory.classPrefix());

            Object settings = factory.create("app", config(Map.of(
                    "app.greeting", "bonjour",
                    "app.times", "3",
                    "app.size", "42",
                    "app.real-name", "aliased",
                    "app.nick", "nn",
                    "app.port", "8080",
                    "app.level", "HIGH",
                    "app.money", "12.50")));

            Class<?> type = settings.getClass();
            assertEquals("bonjour", type.getField("greeting").get(settings));
            var times = type.getDeclaredField("times");
            times.setAccessible(true);
            assertEquals(3, times.get(settings));
            assertEquals(42L, type.getMethod("size").invoke(settings));
            assertEquals("aliased", type.getField("alias").get(settings));
            assertEquals(7, type.getField("fallback").get(settings), "the default value converts");
            assertEquals(Optional.of("nn"), type.getField("nick").get(settings));
            assertEquals(java.util.OptionalInt.of(8080), type.getField("port").get(settings));
            assertEquals("HIGH", type.getField("level").get(settings).toString());
            Object money = type.getField("money").get(settings);
            assertEquals("12.50", money.getClass().getField("amount").get(money));
            assertEquals("static", type.getField("ignored").get(null), "static fields are left alone");
        }
    }

    @Test
    void aFieldWithoutValueKeepsItsInitialValue(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, SETTINGS, TYPES, MONEY)) {
            Object settings = factoryOf(loader, "com.example.app.Settings").create("", config(Map.of()));

            assertEquals("hi", settings.getClass().getField("greeting").get(settings));
            assertEquals(Optional.empty(), settings.getClass().getField("nick").get(settings));
        }
    }

    /** MicroProfile Config 3.1 §5.4: an {@code Optional} of a list, a set or an array converts each element. */
    @Test
    void anOptionalListSetOrArrayMemberConvertsItsElements(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, MULTI, TYPES)) {
            Object multi = factoryOf(loader, "com.example.app.Multi").create("", config(Map.of(
                    "names", "a,b", "numbers", "1,2,1", "ids", "3,4", "counts", "5", "levels", "LOW,HIGH")));

            Class<?> type = multi.getClass();
            assertEquals(Optional.of(List.of("a", "b")), type.getField("names").get(multi));
            assertEquals(Optional.of(Set.of(1, 2)), type.getField("numbers").get(multi));
            assertArrayEquals(new Integer[] {3, 4},
                    (Integer[]) ((Optional<?>) type.getField("ids").get(multi)).orElseThrow());
            assertArrayEquals(new int[] {5},
                    (int[]) ((Optional<?>) type.getField("counts").get(multi)).orElseThrow());
            assertEquals("[LOW, HIGH]",
                    ((Optional<?>) type.getField("levels").get(multi)).orElseThrow().toString());
        }
    }

    /** MicroProfile Config 3.1 §5.4: a value made of separators only is a missing one. */
    @Test
    void anOptionalMultiValuedMemberIsEmptyWithoutElements(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, MULTI, TYPES)) {
            Object multi = factoryOf(loader, "com.example.app.Multi").create("",
                    config(Map.of("names", ",", "ids", ",")));

            Class<?> type = multi.getClass();
            assertEquals(Optional.empty(), type.getField("names").get(multi));
            assertEquals(Optional.empty(), type.getField("numbers").get(multi));
            assertEquals(Optional.empty(), type.getField("ids").get(multi));
        }
    }

    /** MicroProfile Config 3.1 §6.1: {@code defaultValue} applies to a missing property, an optional member included. */
    @Test
    void anOptionalMemberTakesTheDefaultValueOfAMissingProperty(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, DEFAULTED)) {
            Object bean = factoryOf(loader, "com.example.app.Defaulted").create("", config(Map.of()));

            Class<?> type = bean.getClass();
            assertEquals(Optional.of(9), type.getField("maybe").get(bean));
            assertEquals(Optional.of(List.of("x", "y")), type.getField("names").get(bean));
            assertEquals(java.util.OptionalInt.of(1), type.getField("count").get(bean));
            assertEquals(java.util.OptionalLong.of(2L), type.getField("size").get(bean));
            assertEquals(java.util.OptionalDouble.of(2.5d), type.getField("ratio").get(bean));
            assertEquals(Optional.empty(), type.getField("blank").get(bean));
        }
    }

    @Test
    void aPresentPropertyWinsOverTheDefaultValueOfAnOptionalMember(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, DEFAULTED)) {
            Object bean = factoryOf(loader, "com.example.app.Defaulted").create("p",
                    config(Map.of("p.maybe", "3", "p.names", ",", "p.count", "4", "p.size", "5", "p.ratio", "0.5")));

            Class<?> type = bean.getClass();
            assertEquals(Optional.of(3), type.getField("maybe").get(bean));
            assertEquals(Optional.empty(), type.getField("names").get(bean),
                    "a value converting to nothing does not bring the default back");
            assertEquals(java.util.OptionalInt.of(4), type.getField("count").get(bean));
            assertEquals(java.util.OptionalLong.of(5L), type.getField("size").get(bean));
            assertEquals(java.util.OptionalDouble.of(0.5d), type.getField("ratio").get(bean));
        }
    }

    /** MicroProfile Config 3.1 §5.4: a list or a set member converts each element, like an injected one. */
    @Test
    void aListOrSetMemberConvertsItsElements(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, PLAIN)) {
            Object plain = factoryOf(loader, "com.example.app.Plain").create("",
                    config(Map.of("names", "a,b", "numbers", "1,2,1")));

            Class<?> type = plain.getClass();
            assertEquals(List.of("a", "b"), type.getField("names").get(plain));
            assertEquals(Set.of(1, 2), type.getField("numbers").get(plain));
            assertEquals(List.of("x", "y"), type.getField("defaulted").get(plain));
        }
    }

    @Test
    void aMissingListMemberKeepsItsInitialValue(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, PLAIN)) {
            Object plain = factoryOf(loader, "com.example.app.Plain").create("", config(Map.of("names", ",")));

            assertEquals(List.of("initial"), plain.getClass().getField("names").get(plain));
            assertNull(plain.getClass().getField("numbers").get(plain));
        }
    }

    @Test
    void aClassTheGeneratedCodeCannotFillKeepsTheReflectivePath(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, FINAL_FIELD)) {
            assertTrue(factories(loader).stream().noneMatch(f -> f.typeName().equals("com.example.other.Frozen")));
        }
    }

    @Test
    void theGeneratedConvertersCallTheFactoryTheSpecificationPicks(@TempDir Path dir) throws Exception {
        try (var loader = compile(dir, SETTINGS, TYPES, MONEY, CONSUMER)) {
            var converters = converters(loader);
            assertFalse(converters.isEmpty());

            var duration = convert(converters, java.time.Duration.class, "PT5S");
            assertEquals(java.time.Duration.ofSeconds(5), duration);
            assertEquals(java.net.URI.create("https://vidocq.dev"),
                    convert(converters, java.net.URI.class, "https://vidocq.dev"));
            Class<?> money = loader.loadClass("com.example.app.Money");
            Object amount = convert(converters, money, "3");
            assertEquals("3", money.getField("amount").get(amount));
            assertNull(convert(converters, money, ""), "an empty value converts to null");
            assertThrows(IllegalArgumentException.class, () -> convert(converters, money, "bad"));
            var refused = assertThrows(IllegalArgumentException.class, () -> convert(converters, money, "s3cret"));
            assertEquals("Cannot convert the value to com.example.app.Money: java.lang.Exception", refused.getMessage());
            assertNull(refused.getCause(), "the cause of a factory may quote the value");
            Class<?> level = loader.loadClass("com.example.app.Level");
            assertThrows(IllegalArgumentException.class, () -> convert(converters, level, "MEDIUM"));
            assertNull(firstConverter(converters, String.class), "a built-in type is left to Ravel");
        }
    }

    @Test
    void theGeneratedSourcesNeedNoJavaCompilerModule(@TempDir Path dir) throws Exception {
        try (var _ = compile(dir, SETTINGS, TYPES, MONEY, CONSUMER)) {
            var sources = new ArrayList<String>();
            try (var walk = Files.walk(dir.resolve("out"))) {
                for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                    sources.add(Files.readString(file, StandardCharsets.UTF_8));
                }
            }
            assertEquals(2, sources.size(), "the factory of Settings and the converters");
            for (String source : sources) {
                assertFalse(source.contains("javax.annotation.processing"), source);
                assertTrue(source.contains("// @Generated(\"io.vidocq.microprofile.ravel.processor.RavelProcessor\")"
                        + " commented to avoid require in module: the annotation lives in java.compiler"), source);
            }
        }
    }

    // ---- harness ----

    private static Config config(Map<String, String> values) {
        ConfigSource source = new ConfigSource() {
            @Override public Set<String> getPropertyNames() { return values.keySet(); }
            @Override public String getValue(String name) { return values.get(name); }
            @Override public String getName() { return "test"; }
        };
        return ConfigProviderResolver.instance().getBuilder().withSources(source).build();
    }

    private static Object convert(List<GeneratedConverters> all, Class<?> type, String value) {
        var converter = firstConverter(all, type);
        if (converter == null) {
            throw new AssertionError("no generated converter for " + type);
        }
        return converter.convert(value);
    }

    private static org.eclipse.microprofile.config.spi.Converter<?> firstConverter(
            List<GeneratedConverters> all, Class<?> type) {
        for (var converters : all) {
            var converter = converters.converter(type);
            if (converter != null) {
                return converter;
            }
        }
        return null;
    }

    private static GeneratedConfigProperties factoryOf(ClassLoader loader, String type) {
        return factories(loader).stream().filter(f -> f.typeName().equals(type)).findFirst()
                .orElseThrow(() -> new AssertionError("no generated factory for " + type));
    }

    private static List<GeneratedConfigProperties> factories(ClassLoader loader) {
        var all = new ArrayList<GeneratedConfigProperties>();
        ServiceLoader.load(GeneratedConfigProperties.class, loader).forEach(all::add);
        return all;
    }

    private static List<GeneratedConverters> converters(ClassLoader loader) {
        var all = new ArrayList<GeneratedConverters>();
        ServiceLoader.load(GeneratedConverters.class, loader).forEach(all::add);
        return all;
    }

    private static URLClassLoader compile(Path dir, String... sources) throws IOException {
        Path src = dir.resolve("src");
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        var files = new ArrayList<Path>();
        for (String source : sources) {
            String pkg = source.lines().filter(l -> l.startsWith("package ")).findFirst().orElseThrow()
                    .substring("package ".length()).replace(";", "").trim();
            String name = source.lines().filter(l -> l.contains(" class ") || l.contains(" enum "))
                    .findFirst().orElseThrow().replaceAll(".*(class|enum) (\\w+).*", "$2");
            Path file = src.resolve(pkg.replace('.', '/')).resolve(name + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source, StandardCharsets.UTF_8);
            files.add(file);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            String classPath = System.getProperty("java.class.path") + File.pathSeparator
                    + System.getProperty("jdk.module.path", "");
            var task = compiler.getTask(null, fileManager, diagnostics,
                    List.of("-d", out.toString(), "-s", out.toString(), "-classpath", classPath, "-proc:only"),
                    null, fileManager.getJavaFileObjectsFromPaths(files));
            task.setProcessors(List.of(new RavelProcessor()));
            assertTrue(task.call(), () -> "processing failed: " + diagnostics.getDiagnostics());
            var generated = new ArrayList<Path>(files);
            try (var walk = Files.walk(out)) {
                walk.filter(p -> p.toString().endsWith(".java")).forEach(generated::add);
            }
            var compile = compiler.getTask(null, fileManager, diagnostics,
                    List.of("-d", out.toString(), "-classpath", classPath, "-proc:none"),
                    null, fileManager.getJavaFileObjectsFromPaths(generated));
            assertTrue(compile.call(), () -> "compilation failed: " + diagnostics.getDiagnostics());
        }
        return new URLClassLoader(new java.net.URL[] {out.toUri().toURL()}, RavelProcessorTest.class.getClassLoader());
    }
}
