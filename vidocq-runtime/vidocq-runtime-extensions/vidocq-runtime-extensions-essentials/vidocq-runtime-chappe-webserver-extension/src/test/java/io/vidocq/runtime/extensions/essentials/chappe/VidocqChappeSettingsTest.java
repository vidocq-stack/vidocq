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

import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.ServerSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link VidocqChappeSettings}: Chappe's keys, read from the {@code vidocq.*} keys an application writes. Every key the
 * extension read before Chappe had its own settings keeps its name.
 */
class VidocqChappeSettingsTest {

    /** Every key of {@code config-user-keys.properties} that Chappe reads, and the key Chappe asks for. */
    private static final Map<String, String> KEYS = Map.ofEntries(
            Map.entry("http.host", "vidocq.http.host"),
            Map.entry("http.port", "vidocq.http.port"),
            Map.entry("http.insecure-requests", "vidocq.http.insecure-requests"),
            Map.entry("http.max-connections", "vidocq.http.max-connections"),
            Map.entry("http.max-connections-per-address", "vidocq.http.max-connections-per-address"),
            Map.entry("http.stream-idle-timeout", "vidocq.http.stream-idle-timeout"),
            Map.entry("http.http2-connection-window", "vidocq.http.http2-connection-window"),
            Map.entry("http.http2-stream-window", "vidocq.http.http2-stream-window"),
            Map.entry("http.max-open-files", "vidocq.http.max-open-files"),
            Map.entry("http.proxy.trusted", "vidocq.http.proxy.trusted"),
            Map.entry("http.proxy.headers", "vidocq.http.proxy.headers"),
            Map.entry("http.mount.ui.path", "vidocq.http.mount.ui.path"),
            Map.entry("https.host", "vidocq.https.host"),
            Map.entry("https.port", "vidocq.https.port"),
            Map.entry("https.hsts.max-age", "vidocq.https.hsts.max-age"),
            Map.entry("tls.cert", "vidocq.tls.cert"),
            Map.entry("tls.key-store-password", "vidocq.tls.key-store-password"),
            Map.entry("websocket.allowed-origins", "vidocq.websocket.allowed-origins"),
            Map.entry("websocket.require-same-scheme", "vidocq.websocket.require-same-scheme"),
            // The exception: the listeners keep the names they had under vidocq.chappe.
            Map.entry("listeners", "vidocq.chappe.listeners"),
            Map.entry("listener.admin.host", "vidocq.chappe.listener.admin.host"),
            Map.entry("listener.admin.port", "vidocq.chappe.listener.admin.port"),
            Map.entry("listener.admin.tls.cert", "vidocq.chappe.listener.admin.tls.cert"),
            Map.entry("listener.admin.hsts.max-age", "vidocq.chappe.listener.admin.hsts.max-age"),
            Map.entry("listener.admin.proxy.trusted", "vidocq.chappe.listener.admin.proxy.trusted"));

    @Test
    void eachKeyOfChappeReadsTheKeyTheApplicationWrites() {
        KEYS.forEach((chappe, written) -> {
            ChappeSettings settings = VidocqChappeSettings.of(TestConfig.of(Map.of(written, "set")));

            assertEquals(Optional.of("set"), settings.value(chappe), chappe);
            assertEquals(written, settings.name(chappe), chappe);
            assertEquals(Set.of(chappe), settings.keys(), written);
        });
    }

    @Test
    void aKeyThatIsNotSetHasNoValue() {
        ChappeSettings settings = VidocqChappeSettings.of(TestConfig.of(Map.of("http.port", "9090")));

        assertEquals(Optional.empty(), settings.value("http.port"), "a key without vidocq. is not the application's");
        assertEquals(Set.of(), settings.keys());
    }

    @Test
    void theStartOfAKeyIsNamedAsTheStartOfTheKeyOfTheApplication() {
        ChappeSettings settings = VidocqChappeSettings.of(TestConfig.of(Map.of()));

        assertEquals("vidocq.tls.", settings.name("tls."));
        assertEquals("vidocq.chappe.listener.admin.tls.", settings.name("listener.admin.tls."));
    }

    /** {@code vidocq.listener.*} is no key of the application: read as Chappe's, it would be another key. */
    @Test
    void theKeysAreThoseTheApplicationWritesForChappe() {
        ChappeSettings settings = VidocqChappeSettings.of(TestConfig.of(Map.of(
                "vidocq.tls.cert", "cert.pem", "vidocq.chappe.listener.admin.port", "9443",
                "vidocq.chappe.listeners", "default,admin", "vidocq.listener.admin.port", "1",
                "vidocq.listeners", "x", "greeting", "hello", "VIDOCQ_TLS_KEY", "key.pem")));

        assertEquals(Set.of("tls.cert", "listener.admin.port", "listeners"), settings.keys());
    }

    /** A variable lists itself under its own name: Chappe finds it by asking for the key. */
    @Test
    void aVariableAnswersForTheKeyChappeAsksFor() {
        ChappeSettings settings = VidocqChappeSettings.of(TestConfig.ofEnvironment(
                Map.of("VIDOCQ_HTTP_PORT", "9090", "VIDOCQ_CHAPPE_LISTENER_ADMIN_PORT", "9443")));

        assertEquals(Optional.of("9090"), settings.value("http.port"));
        assertEquals(Optional.of("9443"), settings.value("listener.admin.port"));
    }

    /** BUG-20261105-02: between the key and its alias, the source of highest ordinal decides. */
    @Test
    void theAliasOfAHigherSourceIsPreferredToTheKeyOfALowerOne() {
        String key = "listener.default.port";
        String alias = "http.port";
        ChappeSettings commandLineAlias = VidocqChappeSettings.of(TestConfig.ofSources(
                TestConfig.source("system", 400, Map.of("vidocq.http.port", "9090")),
                TestConfig.source("file", 100, Map.of("vidocq.chappe.listener.default.port", "8081"))));
        assertEquals(alias, commandLineAlias.preferred(key, alias));

        ChappeSettings commandLineKey = VidocqChappeSettings.of(TestConfig.ofSources(
                TestConfig.source("system", 400, Map.of("vidocq.chappe.listener.default.port", "9090")),
                TestConfig.source("file", 100, Map.of("vidocq.http.port", "8081"))));
        assertEquals(key, commandLineKey.preferred(key, alias));

        ChappeSettings oneSource = VidocqChappeSettings.of(TestConfig.ofSources(TestConfig.source("file", 100,
                Map.of("vidocq.http.port", "8081", "vidocq.chappe.listener.default.port", "8082"))));
        assertEquals(key, oneSource.preferred(key, alias), "within one source the key wins");

        ChappeSettings noSource = VidocqChappeSettings.of(TestConfig.of(Map.of("vidocq.http.port", "8081")));
        assertEquals(alias, noSource.preferred(key, alias), "no source listed: the key first, then its alias");
    }

    /** The whole way: Chappe reads its listeners from the keys of an application, and names them in its messages. */
    @Test
    void chappeReadsItsListenersFromTheKeysOfTheApplication() {
        ServerSettings server = ServerSettings.read(VidocqChappeSettings.of(TestConfig.of(Map.of(
                "vidocq.chappe.listeners", "default,admin", "vidocq.http.port", "9090",
                "vidocq.chappe.listener.admin.host", "127.0.0.1", "vidocq.chappe.listener.admin.port", "9443",
                "vidocq.http.proxy.trusted", "10.0.0.0/8"))));

        assertEquals(List.of("default http://0.0.0.0:9090", "admin http://127.0.0.1:9443"),
                server.listeners().stream().map(Object::toString).toList());
        assertEquals("Forwarded from 10.0.0.0/8", server.proxies("default").orElseThrow().description());

        IllegalStateException noPort = assertThrows(IllegalStateException.class, reading(
                VidocqChappeSettings.of(TestConfig.of(Map.of("vidocq.chappe.listeners", "admin")))));
        assertEquals("Missing port configuration for listener 'admin' (vidocq.chappe.listener.admin.port)",
                noPort.getMessage());
        IllegalArgumentException badPort = assertThrows(IllegalArgumentException.class, reading(
                VidocqChappeSettings.of(TestConfig.of(Map.of("vidocq.http.port", "eighty")))));
        assertEquals("vidocq.http.port must be a port, 0 to 65535, got 'eighty'", badPort.getMessage());
    }

    /** Reads the listeners of {@code settings}, for a failure to be asserted. */
    private static Executable reading(ChappeSettings settings) {
        return () -> ServerSettings.read(settings);
    }
}
