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
package io.vidocq.runtime.extensions.essentials.chappe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChappeServerBootstrapTest {

    @Test
    void defaultListenerUsedWhenNoConfig() {
        List<ChappeListener> listeners = new ChappeServerBootstrap()
                .resolveListeners(TestConfig.of(Map.of()));
        assertEquals(1, listeners.size());
        assertEquals(ChappeListener.DEFAULT, listeners.get(0).name());
        assertEquals("0.0.0.0", listeners.get(0).host());
        assertEquals(8080, listeners.get(0).port());
    }

    @Test
    void explicitDefaultListenerOverridesHostAndPort() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "9000"
        )));
        assertEquals("127.0.0.1", listeners.get(0).host());
        assertEquals(9000, listeners.get(0).port());
    }

    @Test
    void multiListenerResolvedFromCsv() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.chappe.listeners", "default,admin",
                "vidocq.chappe.listener.admin.host", "127.0.0.1",
                "vidocq.chappe.listener.admin.port", "9090"
        )));
        assertEquals(2, listeners.size());
        assertEquals("default", listeners.get(0).name());
        assertEquals("admin", listeners.get(1).name());
        assertEquals(9090, listeners.get(1).port());
    }

    @Test
    void nonDefaultListenerWithoutPortThrows() {
        var cfg = TestConfig.of(Map.of("vidocq.chappe.listeners", "admin"));
        var bootstrap = new ChappeServerBootstrap();
        var ex = assertThrows(IllegalStateException.class, () -> bootstrap.resolveListeners(cfg));
        assertTrue(ex.getMessage().contains("admin"));
    }

    /** The message named the listener and the key that was not set (BUG-20261205-14). */
    @ParameterizedTest
    @CsvSource({
        "vidocq.http.port, -1",
        "vidocq.http.port, 70000",
        "vidocq.chappe.listener.default.port, 65536"
    })
    void aPortOutOfRangeFailsNamingTheKeyThatHoldsIt(String key, String port) {
        var cfg = TestConfig.of(Map.of(key, port));
        var bootstrap = new ChappeServerBootstrap();

        var e = assertThrows(IllegalArgumentException.class, () -> bootstrap.resolveListeners(cfg));

        assertEquals(key + " must be a port, 0 to 65535, got '" + port + "'", e.getMessage());
    }

    @Test
    void blankEntriesInCsvIgnored() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.chappe.listeners", "default, ,default",
                "vidocq.chappe.listener.default.port", "8081"
        )));
        assertEquals(2, listeners.size());
    }

    @Test
    void priorityIsTenThousand() {
        assertEquals(10_000, new ChappeServerBootstrap().priority());
    }

    // --- vidocq.http.* aliases (Vidocq/chappe#7) ------------------------------------------------
    // The published documentation, the CLI (`vidocq run --port`) and every scaffolded
    // vidocq.properties use vidocq.http.port. It used to be read by nobody, so the application
    // silently stayed on 8080 — invisible whenever the configured value happened to be the default.

    @Test
    void httpPortAliasConfiguresTheDefaultListener() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.http.port", "9099"
        )));
        assertEquals(1, listeners.size());
        assertEquals(9099, listeners.get(0).port());
    }

    @Test
    void httpHostAliasConfiguresTheDefaultListener() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.http.host", "127.0.0.1"
        )));
        assertEquals("127.0.0.1", listeners.get(0).host());
    }

    @Test
    void listenerKeyWinsOverTheHttpAlias() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.of(Map.of(
                "vidocq.http.port", "9099",
                "vidocq.http.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "9100",
                "vidocq.chappe.listener.default.host", "10.0.0.1"
        )));
        assertEquals(9100, listeners.get(0).port(), "the explicit listener key is the more specific one");
        assertEquals("10.0.0.1", listeners.get(0).host());
    }

    // --- Across sources, the ordinal decides (BUG-20261105-02) ---------------------------------
    // The cassini example's vidocq.properties sets vidocq.chappe.listener.default.port=8080, and
    // -Dvidocq.http.port=9099 left the application on 8080, silently: the explicit key won from any
    // source, so the documented alias could not override a file.

    @Test
    void httpPortAliasOfAHigherSourceWinsOverTheListenerKeyOfAFile() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.ofSources(
                TestConfig.source("system properties", 400, Map.of("vidocq.http.port", "9099")),
                TestConfig.source("vidocq.properties", 100, Map.of("vidocq.chappe.listener.default.port", "8080"))));
        assertEquals(9099, listeners.get(0).port(), "-Dvidocq.http.port outranks the application's file");
    }

    @Test
    void httpHostAliasOfAHigherSourceWinsOverTheListenerKeyOfAFile() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.ofSources(
                TestConfig.source("environment", 300, Map.of("vidocq.http.host", "127.0.0.1")),
                TestConfig.source("vidocq.properties", 100, Map.of("vidocq.chappe.listener.default.host", "0.0.0.0"))));
        assertEquals("127.0.0.1", listeners.get(0).host());
    }

    @Test
    void listenerKeyOfAHigherSourceWinsOverTheAliasOfAFile() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.ofSources(
                TestConfig.source("system properties", 400, Map.of("vidocq.chappe.listener.default.port", "9100")),
                TestConfig.source("vidocq.properties", 100, Map.of("vidocq.http.port", "9099"))));
        assertEquals(9100, listeners.get(0).port());
    }

    @Test
    void inOneSourceTheListenerKeyStillWinsOverTheAlias() {
        var listeners = new ChappeServerBootstrap().resolveListeners(TestConfig.ofSources(
                TestConfig.source("system properties", 400, Map.of(
                        "vidocq.http.port", "9099",
                        "vidocq.chappe.listener.default.port", "9100")),
                TestConfig.source("vidocq.properties", 100, Map.of("vidocq.http.port", "8080"))));
        assertEquals(9100, listeners.get(0).port(), "the explicit listener key is the more specific one");
    }

    @Test
    void httpAliasAppliesOnlyToTheDefaultListener() {
        // A named listener has no implicit port, and the alias must not silently satisfy it:
        // vidocq.http.* means "the application's HTTP endpoint", i.e. the listener named 'default'.
        var cfg = TestConfig.of(Map.of(
                "vidocq.chappe.listeners", "admin",
                "vidocq.http.port", "9099"));
        var bootstrap = new ChappeServerBootstrap();
        var ex = assertThrows(IllegalStateException.class, () -> bootstrap.resolveListeners(cfg));
        assertTrue(ex.getMessage().contains("admin"));
    }
}
