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

import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link VidocqConfigImpl} is a facade over MicroProfile Config (Vidocq/vidocq#925): the semantics are Ravel's, and
 * the facade adds {@link Path} and failures that never quote a value.
 */
class VidocqConfigImplTest {

    @Test
    void returnsEmptyWhenNoSourceKnowsKey() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("A", 100, Map.of())));
        assertEquals(Optional.empty(), cfg.getValue("missing"));
    }

    @Test
    void higherOrdinalWins() {
        ConfigSource low = source("low", 100, Map.of("k", "low"));
        ConfigSource high = source("high", 500, Map.of("k", "high"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(low, high));
        assertEquals("high", cfg.getValue("k").orElseThrow());
    }

    @Test
    void fallsThroughToNextSourceWhenMissing() {
        ConfigSource low = source("low", 100, Map.of("k", "fallback"));
        ConfigSource high = source("high", 500, Map.of("other", "x"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(low, high));
        assertEquals("fallback", cfg.getValue("k").orElseThrow());
    }

    @Test
    void convertsBuiltinTypes() {
        ConfigSource s = source("s", 100, Map.of(
                "port", "8080",
                "enabled", "true",
                "timeout", "PT30S",
                "ratio", "0.5",
                "uri", "http://example.com",
                "path", "/tmp/foo"
        ));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(s));
        assertEquals(8080, cfg.getValue("port", Integer.class).orElseThrow());
        assertEquals(true, cfg.getValue("enabled", Boolean.class).orElseThrow());
        assertEquals(Duration.ofSeconds(30), cfg.getValue("timeout", Duration.class).orElseThrow());
        assertEquals(0.5d, cfg.getValue("ratio", Double.class).orElseThrow());
        assertEquals(URI.create("http://example.com"), cfg.getValue("uri", URI.class).orElseThrow());
        assertEquals(Path.of("/tmp/foo"), cfg.getValue("path", Path.class).orElseThrow());
    }

    @Test
    void defaultValueWhenMissing() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of());
        assertEquals(42, cfg.getValue("absent", Integer.class, 42));
    }

    @Test
    void parsesListSplittingOnComma() {
        ConfigSource s = source("s", 100, Map.of("items", "a,b,c"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(s));
        assertEquals(List.of("a", "b", "c"), cfg.getValues("items", String.class));
    }

    @Test
    void parsesListWithEscapedComma() {
        ConfigSource s = source("s", 100, Map.of("items", "a\\,b,c"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(s));
        assertEquals(List.of("a,b", "c"), cfg.getValues("items", String.class));
    }

    @Test
    void emptyListWhenKeyMissing() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of());
        assertTrue(cfg.getValues("absent", Integer.class).isEmpty());
    }

    @Test
    void unionOfPropertyNames() {
        ConfigSource a = source("a", 100, Map.of("x", "1", "y", "2"));
        ConfigSource b = source("b", 200, Map.of("y", "3", "z", "4"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(a, b));
        List<String> names = new ArrayList<>();
        cfg.getPropertyNames().forEach(names::add);
        assertEquals(Set.of("x", "y", "z"), new java.util.HashSet<>(names));
    }

    @Test
    void sourcesExposedInDescendingOrdinal() {
        ConfigSource a = source("low", 10, Map.of());
        ConfigSource b = source("high", 100, Map.of());
        ConfigSource c = source("mid", 50, Map.of());
        VidocqConfig cfg = new VidocqConfigImpl(List.of(a, b, c));
        List<String> names = new ArrayList<>();
        cfg.getConfigSources().forEach(s -> names.add(s.getName()));
        assertEquals(List.of("high", "mid", "low"), names);
    }

    /**
     * {@code For input string: "abc"}, with no word of the key (BUG-20261205-14); the value, which may be a secret,
     * stays out of the message and of any cause (BUG-20261216-09).
     */
    @Test
    void aValueThatDoesNotConvertNamesItsKey() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("vidocq.http.port", "abc"))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> cfg.getValue("vidocq.http.port", Integer.class, 8080));

        assertEquals("vidocq.http.port is not a valid Integer (NumberFormatException): expected an integer within"
                + " the range of Integer", e.getMessage());
        assertNull(e.getCause());
    }

    @Test
    void anItemOfAListThatDoesNotConvertNamesItsKey() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("ports", "1,x"))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> cfg.getValues("ports", Integer.class));

        assertEquals("ports is not a valid list of Integer (NumberFormatException): expected an integer within the"
                + " range of Integer", e.getMessage());
        assertNull(e.getCause());
    }

    @Test
    void aDurationThatDoesNotParseNamesItsKey() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("timeout", "soon"))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> cfg.getValue("timeout", Duration.class));

        assertEquals("timeout is not a valid Duration (DateTimeParseException): expected an ISO-8601 duration such"
                + " as PT30S", e.getMessage());
        assertNull(e.getCause());
    }

    // ---------- what changed with the native engine gone (Vidocq/vidocq#925) ----------

    /** The native engine answered an empty string. */
    @Test
    void anEmptyValueIsNoValue() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("k", ""))));

        assertEquals(Optional.empty(), cfg.getValue("k"));
        assertEquals(Optional.empty(), cfg.getValue("k", String.class));
        assertEquals(8080, cfg.getValue("k", Integer.class, 8080));
        assertEquals(List.of(), cfg.getValues("k", String.class));
    }

    /** The native engine failed on anything but true, false, yes, no, y, n, on, off, 1 and 0. */
    @Test
    void aBooleanIsTrueForTheFiveMicroProfileWordsAndFalseForAnythingElse() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("a", "true", "b", "YES", "c", "y",
                "d", "On", "e", "1", "f", "maybe", "g", "no", "h", "0"))));

        for (String key : List.of("a", "b", "c", "d", "e")) {
            assertEquals(Optional.of(true), cfg.getValue(key, Boolean.class), key);
        }
        for (String key : List.of("f", "g", "h")) {
            assertEquals(Optional.of(false), cfg.getValue(key, Boolean.class), key);
        }
    }

    /** The native engine kept the empty items: {@code [a, , b, ]}. */
    @Test
    void aListDropsItsEmptyItems() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("items", "a,,b,"))));

        assertEquals(List.of("a", "b"), cfg.getValues("items", String.class));
    }

    // ---------- what the facade adds to MicroProfile Config ----------

    /** MicroProfile Config has no converter for {@link Path}: the facade converts it. */
    @Test
    void aPathIsConvertedByTheFacade() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100,
                Map.of("one", "/var/www", "relative", "conf/tls.pem", "many", "/a,/b/c"))));

        assertEquals(Optional.of(Path.of("/var/www")), cfg.getValue("one", Path.class));
        assertEquals(Optional.of(Path.of("conf", "tls.pem")), cfg.getValue("relative", Path.class));
        assertEquals(List.of(Path.of("/a"), Path.of("/b/c")), cfg.getValues("many", Path.class));
        assertEquals(Optional.empty(), cfg.getValue("absent", Path.class));
        assertEquals(List.of(), cfg.getValues("absent", Path.class));
    }

    /** What MicroProfile Config converts and the native engine did not: an enum, a class with a constructor. */
    @Test
    void anyTypeMicroProfileConfigConvertsIsConverted() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("unit", "SECONDS", "n", "1.5"))));

        assertEquals(Optional.of(java.util.concurrent.TimeUnit.SECONDS),
                cfg.getValue("unit", java.util.concurrent.TimeUnit.class));
        assertEquals(Optional.of(new java.math.BigDecimal("1.5")), cfg.getValue("n", java.math.BigDecimal.class));
    }

    /** Ravel quotes the value of an expression it cannot close: the facade names the key alone (BUG-20261216-09). */
    @Test
    void anExpressionThatCannotBeExpandedNamesItsKeyAndNeverItsValue() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100,
                Map.of("open", "s3cr3t-${unclosed", "a", "${b}", "b", "${a}"))));

        IllegalArgumentException open = assertThrows(IllegalArgumentException.class, () -> cfg.getValue("open"));
        assertEquals("The property expression of open cannot be expanded: a ${ has no closing brace",
                open.getMessage());
        assertNull(open.getCause());
        IllegalArgumentException circular = assertThrows(IllegalArgumentException.class, () -> cfg.getValue("a"));
        assertEquals("The property expression of a cannot be expanded: it comes back to a key it expands",
                circular.getMessage());
    }

    /** Whatever type the key is read as, a broken expression is one: it is not a value of the wrong type. */
    @Test
    void anExpressionThatCannotBeExpandedIsReportedAsOneForATypedValueAndForAList() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100,
                Map.of("open", "s3cr3t-${unclosed", "a", "${b}", "b", "${a}"))));

        IllegalArgumentException open =
                assertThrows(IllegalArgumentException.class, () -> cfg.getValue("open", Integer.class));
        assertEquals("The property expression of open cannot be expanded: a ${ has no closing brace",
                open.getMessage());
        IllegalArgumentException circular =
                assertThrows(IllegalArgumentException.class, () -> cfg.getValues("a", Duration.class));
        assertEquals("The property expression of a cannot be expanded: it comes back to a key it expands",
                circular.getMessage());
    }

    /** One configuration for the application and its extensions: MicroProfile Config's, with its sources. */
    @Test
    void theConfigurationOfTheApplicationIsMicroProfileConfigs() {
        String key = "vidocq.test.facade." + System.nanoTime();
        System.setProperty(key, "from-system");
        try {
            VidocqConfigImpl cfg = new VidocqConfigImpl();

            assertEquals(Optional.of("from-system"), cfg.getValue(key));
            assertEquals("from-system",
                    org.eclipse.microprofile.config.ConfigProvider.getConfig().getValue(key, String.class));
            List<String> sources = new ArrayList<>();
            cfg.getConfigSources().forEach(source -> sources.add(source.getName() + " " + source.getOrdinal()));
            assertTrue(sources.containsAll(List.of("StartProperties 450", "VidocqPropertiesConfigSource 105",
                    "ApplicationPropertiesConfigSource 100")), sources::toString);
            assertTrue(sources.stream().anyMatch(source -> source.startsWith("ExternalFile(")), sources::toString);
        } finally {
            System.clearProperty(key);
            VidocqConfigImpl.release(Thread.currentThread().getContextClassLoader());
        }
    }

    /** Each type gives a fixed hint, and none quotes the value that failed. */
    @Test
    void theHintOfEachTypeNeverQuotesTheValue() {
        String value = "s3cr3t-value";
        Map<Class<?>, String> keys = Map.of(Long.class, "a", Double.class, "b", Float.class, "c", URI.class, "d",
                Path.class, "e", long.class, "f", java.util.concurrent.TimeUnit.class, "a");
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("a", value, "b", value, "c",
                value, "d", "s3cr3t value with spaces", "e", "s3cr3t\u0000", "f", value))));

        keys.forEach((type, key) -> {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> cfg.getValue(key, type));
            assertTrue(e.getMessage().startsWith(key + " is not a valid " + type.getSimpleName() + " ("),
                    e.getMessage());
            assertTrue(e.getMessage().contains("): expected "), e.getMessage());
            assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
            assertNull(e.getCause());
        });
    }

    @Test
    void throwsWhenNothingConvertsToTheType() {
        ConfigSource s = source("s", 100, Map.of("k", "v"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(s));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> cfg.getValue("k", Runnable.class));
        assertEquals("k is not a valid Runnable (IllegalArgumentException): expected a value of type Runnable",
                e.getMessage());
    }

    @Test
    void expandsAPropertyExpressionBeforeConverting() {
        // BUG-20261114-01: the port of the default listener written as an expression in vidocq.properties
        ConfigSource file = source("vidocq.properties", 100,
                Map.of("vidocq.chappe.listener.default.port", "${DASHBOARD_PORT:8080}"));
        assertEquals(8080, new VidocqConfigImpl(List.of(file))
                .getValue("vidocq.chappe.listener.default.port", Integer.class).orElseThrow());

        ConfigSource env = source("env", 300, Map.of("DASHBOARD_PORT", "9090"));
        assertEquals(9090, new VidocqConfigImpl(List.of(file, env))
                .getValue("vidocq.chappe.listener.default.port", Integer.class).orElseThrow());
    }

    @Test
    void anExpressionWhoseKeyHasNoValueLeavesTheKeyWithoutValue() {
        VidocqConfig cfg = new VidocqConfigImpl(List.of(source("s", 100, Map.of("k", "${missing}"))));
        assertEquals(Optional.empty(), cfg.getValue("k"));
        assertEquals(42, cfg.getValue("k", Integer.class, 42));
    }

    @Test
    void expandsAListBeforeSplittingIt() {
        ConfigSource s = source("s", 100, Map.of("items", "${base},c", "base", "a,b"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(s));
        assertEquals(List.of("a", "b", "c"), cfg.getValues("items", String.class));
    }

    @Test
    void theMicroProfileKeyTurnsTheExpansionOff() {
        ConfigSource s = source("s", 100, Map.of("k", "${other}", "other", "x",
                "mp.config.property.expressions.enabled", "false"));
        assertEquals("${other}", new VidocqConfigImpl(List.of(s)).getValue("k").orElseThrow());
    }

    // ---------- configuration profiles (BUG-20261123-46, MicroProfile Config 3.1 "Config Profile") ----------

    @Test
    void theVidocqProfileMakesAProfiledKeyOverrideThePlainOne() {
        ConfigSource sys = source("sys", 400, Map.of("vidocq.profile", "dev"));
        ConfigSource file = source("vidocq.properties", 100,
                Map.of("vidocq.http.port", "8080", "%dev.vidocq.http.port", "8081"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(sys, file));
        assertEquals(8081, cfg.getValue("vidocq.http.port", Integer.class).orElseThrow());
    }

    @Test
    void aProfiledKeyIsIgnoredWithoutAProfileOrUnderAnotherOne() {
        Map<String, String> data = Map.of("vidocq.http.port", "8080", "%dev.vidocq.http.port", "8081");
        assertEquals("8080", new VidocqConfigImpl(List.of(source("file", 100, data)))
                .getValue("vidocq.http.port").orElseThrow());

        ConfigSource prod = source("sys", 400, Map.of("vidocq.profile", "prod"));
        assertEquals("8080", new VidocqConfigImpl(List.of(prod, source("file", 100, data)))
                .getValue("vidocq.http.port").orElseThrow());
    }

    @Test
    void theMicroProfileProfileKeyActivatesAProfileWhenVidocqNamesNone() {
        ConfigSource file = source("file", 100,
                Map.of("mp.config.profile", "dev", "k", "plain", "%dev.k", "dev"));
        assertEquals("dev", new VidocqConfigImpl(List.of(file)).getValue("k").orElseThrow());
    }

    @Test
    void theVidocqProfileWinsOverTheMicroProfileOne() {
        ConfigSource file = source("file", 100, Map.of("mp.config.profile", "prod", "vidocq.profile", "dev",
                "k", "plain", "%dev.k", "dev", "%prod.k", "prod"));
        assertEquals("dev", new VidocqConfigImpl(List.of(file)).getValue("k").orElseThrow());
    }

    @Test
    void aPlainKeyOfAHigherOrdinalSourceStillWinsOverAProfiledKeyOfALowerOne() {
        ConfigSource sys = source("sys", 400, Map.of("vidocq.profile", "dev", "k", "sys"));
        ConfigSource file = source("file", 100, Map.of("%dev.k", "dev"));
        ConfigSource env = source("env", 300, Map.of("%dev.other", "env-dev"));
        ConfigSource low = source("low", 50, Map.of("other", "low"));
        VidocqConfig cfg = new VidocqConfigImpl(List.of(sys, file, env, low));
        assertEquals("sys", cfg.getValue("k").orElseThrow());
        assertEquals("env-dev", cfg.getValue("other").orElseThrow());
    }

    @Test
    void anExpressionResolvesTheProfiledValueOfTheKeyItNames() {
        ConfigSource file = source("file", 100, Map.of("vidocq.profile", "dev",
                "url", "http://${host}:8080", "host", "example.com", "%dev.host", "localhost"));
        assertEquals("http://localhost:8080", new VidocqConfigImpl(List.of(file)).getValue("url").orElseThrow());
    }

    @Test
    void theActiveProfileIsReadAsTheSourcesHoldIt() {
        ConfigSource file = source("file", 100, Map.of("vidocq.profile", " dev ", "%dev.vidocq.profile", "other"));
        assertEquals(Optional.of("dev"), new VidocqConfigImpl(List.of(file)).activeProfile());
        assertEquals(Optional.empty(), new VidocqConfigImpl(List.of(source("empty", 100, Map.of()))).activeProfile());
    }

    /** Ravel reads a source through a twin for its profiled keys: the sources are listed once each. */
    @Test
    void underAProfileEachSourceIsListedOnceUnderItsOwnNameAndOrdinal() {
        ConfigSource sys = source("sys", 400, Map.of("vidocq.profile", "dev"));
        ConfigSource file = source("file", 100, Map.of("k", "plain", "%dev.k", "dev"));
        List<String> sources = new ArrayList<>();
        new VidocqConfigImpl(List.of(file, sys)).getConfigSources()
                .forEach(s -> sources.add(s.getName() + " " + s.getOrdinal() + " " + s.getValue("%dev.k")));

        assertEquals(List.of("VidocqProfileConfigSource 1000 null", "sys 400 null", "file 100 dev"), sources);
    }

    @Test
    void theActiveProfileExposesItsKeysUnderTheirPlainNames() {
        ConfigSource file = source("file", 100,
                Map.of("vidocq.profile", "dev", "%dev.only.in.dev", "x", "%prod.only.in.prod", "y"));
        List<String> names = new ArrayList<>();
        new VidocqConfigImpl(List.of(file)).getPropertyNames().forEach(names::add);
        assertTrue(names.contains("only.in.dev"), names::toString);
        assertFalse(names.contains("only.in.prod"), names::toString);
    }

    private static ConfigSource source(String name, int ordinal, Map<String, String> data) {
        return new ConfigSource() {
            @Override public String getName() { return name; }
            @Override public int getOrdinal() { return ordinal; }
            @Override public String getValue(String key) { return data.get(key); }
            @Override public Set<String> getPropertyNames() { return data.keySet(); }
        };
    }
}
