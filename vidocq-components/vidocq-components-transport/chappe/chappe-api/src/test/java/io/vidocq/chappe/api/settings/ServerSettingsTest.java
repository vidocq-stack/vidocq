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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** {@link ServerSettings}: the listeners, the limits, the origins and the mounts of {@link ChappeSettings}. */
class ServerSettingsTest {

    @Test
    void withoutASettingThereIsOneListenerOnPort8080() {
        ServerSettings server = ServerSettings.read(ChappeSettings.of(Map.of()));

        assertEquals(
                List.of("default http://0.0.0.0:8080"),
                server.listeners().stream().map(ListenerSettings::toString).toList());
        assertEquals(Optional.empty(), server.https().map(ListenerSettings::name));
        assertEquals(InsecureRequests.ENABLED, server.insecureRequests());
        assertEquals(Optional.empty(), server.proxies(ListenerSettings.DEFAULT).map(TrustedProxySettings::ranges));
        assertEquals(List.of(), server.mounts());
    }

    @Test
    void theAliasesPlaceTheDefaultListenerAndEachOtherListenerHasItsKeys() {
        ServerSettings server = ServerSettings.read(ChappeSettings.of(Map.of(
                "listeners",
                "default, admin",
                "http.host",
                "127.0.0.1",
                "http.port",
                "9090",
                "listener.admin.host",
                "::1",
                "listener.admin.port",
                "0")));

        assertEquals(
                List.of("default http://127.0.0.1:9090", "admin http://::1:0"),
                server.listeners().stream().map(ListenerSettings::toString).toList());
    }

    /** One source for both: the key of the listener wins over its alias, being the more specific. */
    @Test
    void theKeyOfTheDefaultListenerWinsOverItsAliasInOneSource() {
        ServerSettings server =
                ServerSettings.read(ChappeSettings.of(Map.of("http.port", "9090", "listener.default.port", "9191")));

        assertEquals(9191, server.listeners().getFirst().port());
    }

    /** BUG-20261105-02: the settings say which of the two a source of higher priority sets. */
    @Test
    void theAliasWinsWhenTheSettingsPreferIt() {
        Map<String, String> values = Map.of("http.port", "9090", "listener.default.port", "9191");
        ChappeSettings aliasOnTheCommandLine = new ChappeSettings() {
            @Override
            public Optional<String> value(String key) {
                return Optional.ofNullable(values.get(key));
            }

            @Override
            public String preferred(String key, String alias) {
                return alias;
            }
        };

        assertEquals(
                9090,
                ServerSettings.read(aliasOnTheCommandLine)
                        .listeners()
                        .getFirst()
                        .port());
    }

    @Test
    void aListenerOtherThanTheDefaultOneNeedsItsPort() {
        IllegalStateException e =
                assertThrows(IllegalStateException.class, reading(ChappeSettings.of(Map.of("listeners", "admin"))));

        assertEquals("Missing port configuration for listener 'admin' (listener.admin.port)", e.getMessage());
    }

    @Test
    void aPortThatIsNoneFailsNamingItsKeyAsTheSettingsWriteIt() {
        for (String port : List.of("abc", "-1", "65536")) {
            IllegalArgumentException standalone =
                    assertThrows(IllegalArgumentException.class, reading(ChappeSettings.of(Map.of("http.port", port))));
            assertEquals("http.port must be a port, 0 to 65535, got '" + port + "'", standalone.getMessage());

            IllegalArgumentException written = assertThrows(
                    IllegalArgumentException.class,
                    reading(TestConfig.of(Map.of("vidocq.chappe.listener.default.port", port))));
            assertEquals(
                    "vidocq.chappe.listener.default.port must be a port, 0 to 65535, got '" + port + "'",
                    written.getMessage());
        }
    }

    @Test
    void aLimitThatIsNoneFailsNamingItsKey() {
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, reading(ChappeSettings.of(Map.of("http.max-connections", "0"))));

        assertEquals(
                "http.max-connections is a positive number of connections, or -1 for no limit, got '0'",
                e.getMessage());
    }

    @Test
    void theOriginsOfTheWebSocketRoutesAreRead() {
        ServerSettings server =
                ServerSettings.read(ChappeSettings.of(Map.of("websocket.allowed-origins", "https://shop.example")));
        assertTrue(server.webSocketOrigins().toString().contains("shop.example"), server.webSocketOrigins()::toString);

        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                reading(TestConfig.of(Map.of("vidocq.websocket.allowed-origins", "not an origin"))));
        assertTrue(e.getMessage().startsWith("vidocq.websocket.allowed-origins is invalid: "), e.getMessage());
    }

    @Test
    void theProxiesOfAListenerAreThoseOfItsKeys() {
        ServerSettings server = ServerSettings.read(ChappeSettings.of(Map.of(
                "listeners",
                "default,admin",
                "listener.admin.port",
                "9443",
                "http.proxy.trusted",
                "10.0.0.0/8",
                "listener.admin.proxy.trusted",
                "::1",
                "listener.admin.proxy.headers",
                "x-forwarded")));

        assertEquals(
                "Forwarded from 10.0.0.0/8",
                server.proxies("default").orElseThrow().description());
        assertEquals(
                "Forwarded from 10.0.0.0/8",
                server.proxies("https").orElseThrow().description());
        TrustedProxySettings admin = server.proxies("admin").orElseThrow();
        assertEquals("X-Forwarded-* from ::1", admin.description());
        assertEquals("::1", admin.ranges());
        assertFalse(admin.trustsEveryAddress());
    }

    // ------------------------------------------------------------------------------------------- mounts

    @Test
    void theMountsAreReadTheHighestPriorityFirst() {
        ServerSettings server = ServerSettings.read(ChappeSettings.of(Map.of(
                "http.mount.ui.path",
                "/",
                "http.mount.ui.type",
                "static",
                "http.mount.ui.classpath",
                "static",
                "http.mount.api.path",
                "/api/",
                "http.mount.api.type",
                "restful",
                "http.mount.api.listener",
                "admin",
                "http.mount.first.path",
                "/x",
                "http.mount.first.priority",
                "100")));

        List<MountSettings> mounts = server.mounts();

        assertEquals(
                List.of("first /x default 100", "api /api admin 4", "ui  default 0"),
                mounts.stream()
                        .map(m -> m.name() + " " + m.path() + " " + m.listener() + " " + m.priority())
                        .toList());
        assertEquals(Optional.of("restful"), mounts.get(1).type());
        assertEquals(Optional.of("static"), mounts.get(2).value("classpath"));
        assertEquals("http.mount.ui.classpath", mounts.get(2).keyName("classpath"));
    }

    @Test
    void theKeysOfAMountWithoutItsPathFail() {
        IllegalStateException e = assertThrows(
                IllegalStateException.class,
                readingMounts(TestConfig.of(
                        Map.of("vidocq.http.mount.ui.type", "static", "vidocq.http.mount.ui.classpath", "static"))));

        assertEquals(
                "Mount 'ui' has no vidocq.http.mount.ui.path, the key that declares a mount, so"
                        + " vidocq.http.mount.ui.classpath, vidocq.http.mount.ui.type would be ignored. Add"
                        + " vidocq.http.mount.ui.path (/ for the root). A mount name has no dot.",
                e.getMessage());
    }

    @Test
    void aPriorityThatIsNoNumberFailsNamingItsKey() {
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                readingMounts(ChappeSettings.of(Map.of("http.mount.ui.path", "/", "http.mount.ui.priority", "high"))));

        assertEquals("http.mount.ui.priority is a whole number, got 'high'", e.getMessage());
    }

    @Test
    void aFlagOfAMountIsTrueOrFalseInTheWordsAnApplicationWrites() {
        MountSettings mount = MountSettings.of(
                ChappeSettings.of(Map.of(
                        "http.mount.ui.a",
                        "YES",
                        "http.mount.ui.b",
                        "off",
                        "http.mount.ui.c",
                        "1",
                        "http.mount.ui.d",
                        "maybe")),
                "ui");

        assertTrue(mount.flag("a", false));
        assertFalse(mount.flag("b", true));
        assertTrue(mount.flag("c", false));
        assertTrue(mount.flag("unset", true));
        assertEquals(
                "http.mount.ui.d is true or false, got 'maybe'",
                assertThrows(IllegalArgumentException.class, () -> mount.flag("d", false))
                        .getMessage());
    }

    @Test
    void aStaticMountNeedsOneOfItsTwoRoots() {
        MountSettings neither = MountSettings.of(TestConfig.of(Map.of("vidocq.http.mount.ui.path", "/")), "ui");
        assertEquals(
                "Mount 'ui' (type=static) requires either vidocq.http.mount.ui.classpath or .filesystem",
                assertThrows(IllegalStateException.class, neither::staticFiles).getMessage());

        MountSettings both = MountSettings.of(
                ChappeSettings.of(Map.of("http.mount.ui.classpath", "static", "http.mount.ui.filesystem", "/var/www")),
                "ui");
        assertEquals(
                "Mount 'ui' declares both classpath and filesystem — pick one.",
                assertThrows(IllegalStateException.class, both::staticFiles).getMessage());
    }

    // ------------------------------------------------------------------------------------ ChappeSettings

    @Test
    void settingsOfAMapListTheirKeysAndNameThemAsTheyAre() {
        ChappeSettings settings = ChappeSettings.of(Map.of("http.port", "8080"));

        assertEquals(Optional.of("8080"), settings.value("http.port"));
        assertEquals(Set.of("http.port"), settings.keys());
        assertEquals("tls.cert", settings.name("tls.cert"));
        assertEquals("http.port", settings.preferred("http.port", "listener.default.port"));
        assertEquals("listener.default.port", settings.preferred("tls.cert", "listener.default.port"));
    }

    @Test
    void aLookupAloneIsEnoughToBeSettings() {
        ChappeSettings settings = key -> "http.port".equals(key) ? Optional.of("9090") : Optional.empty();

        assertEquals(Set.of(), settings.keys());
        assertEquals(9090, ServerSettings.read(settings).listeners().getFirst().port());
    }

    /** Reads the listeners of {@code settings}, for a failure to be asserted. */
    /** A blank value is not set: the blank key of the default listener leaves its alias to be read. */
    @Test
    void aBlankKeyOfTheDefaultListenerLeavesItsAlias() {
        ServerSettings server =
                ServerSettings.read(ChappeSettings.of(Map.of("listener.default.port", " ", "http.port", "9090")));

        assertEquals(9090, server.listeners().getFirst().port());
    }

    @Test
    void aBlankListenerOfAMountIsTheDefaultOne() {
        ServerSettings server = ServerSettings.read(
                ChappeSettings.of(Map.of("http.mount.ui.path", "/ui", "http.mount.ui.listener", " ")));

        assertEquals(ListenerSettings.DEFAULT, server.mounts().getFirst().listener());
    }

    /** One server per name: the second listener of a name would replace the first, which would never start. */
    @Test
    void aListenerNamedTwiceIsRefusedWhenTheServersAreBuilt() {
        ServerSettings server = ServerSettings.read(
                ChappeSettings.of(Map.of("listeners", "admin, admin", "listener.admin.port", "0")));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> server.listen(_ -> null));

        assertEquals("Listener 'admin' is named twice in listeners", refused.getMessage());
    }

    /** The HTTPS listener of {@code tls.*} is named https: a listener of that name would be replaced by it. */
    @Test
    void aListenerNamedAsTheHttpsOneIsRefusedWhenTheServersAreBuilt() throws Exception {
        TlsFiles files = TlsFiles.generate();
        try {
            ServerSettings server = ServerSettings.read(ChappeSettings.of(Map.of(
                    "listeners",
                    "default, https",
                    "listener.https.port",
                    "0",
                    "tls.cert",
                    files.serverCert.toString(),
                    "tls.key",
                    files.serverKey.toString())));

            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> server.listen(_ -> null));

            assertEquals(
                    "Listener 'https' is the HTTPS listener of https.* and tls.*; give the listener of listeners"
                            + " another name",
                    refused.getMessage());
        } finally {
            files.delete();
        }
    }

    private static Executable reading(ChappeSettings settings) {
        return () -> ServerSettings.read(settings);
    }

    /** Reads the mounts of {@code settings}, for a failure to be asserted. */
    private static Executable readingMounts(ChappeSettings settings) {
        return () -> MountSettings.read(settings);
    }
}
