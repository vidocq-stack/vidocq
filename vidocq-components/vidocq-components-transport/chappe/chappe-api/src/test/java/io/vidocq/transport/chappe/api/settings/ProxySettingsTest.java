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
package io.vidocq.transport.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/** The keys of {@code vidocq.http.proxy.*} and {@code vidocq.chappe.listener.<name>.proxy.*}, without sockets. */
class ProxySettingsTest {

    private static final String TRUSTED = "vidocq.http.proxy.trusted";
    private static final String HEADERS = "vidocq.http.proxy.headers";

    @Test
    void nobodyIsTrustedByDefault() {
        assertEquals(Optional.empty(), ProxySettings.ofListener(TestConfig.of(Map.of()), "default"));
        assertEquals(Optional.empty(), ProxySettings.ofListener(TestConfig.of(Map.of(TRUSTED, " ")), "default"));
    }

    @Test
    void theForwardedHeaderIsTheDefaultStyle() {
        ProxySettings settings = read(Map.of(TRUSTED, "10.0.0.0/8, ::1"), "default");

        assertEquals(ProxySettings.Style.FORWARDED, settings.style());
        assertTrue(settings.trusted().contains(InetAddress.ofLiteral("10.1.2.3")));
        assertEquals("Forwarded from 10.0.0.0/8, ::1", settings.describe());
    }

    @Test
    void theXForwardedHeadersAreAskedFor() {
        ProxySettings settings = read(Map.of(TRUSTED, "127.0.0.1", HEADERS, " X-Forwarded "), "https");

        assertEquals(ProxySettings.Style.X_FORWARDED, settings.style());
        assertEquals("X-Forwarded-* from 127.0.0.1", settings.describe());
        assertEquals(
                ProxySettings.Style.FORWARDED,
                read(Map.of(TRUSTED, "::1", HEADERS, "forwarded"), "default").style());
    }

    @Test
    void theHttpsListenerSharesTheProxiesOfTheDefaultOne() {
        Map<String, String> config = Map.of(TRUSTED, "10.0.0.0/8");

        assertEquals(read(config, "default").describe(), read(config, "https").describe());
    }

    @Test
    void anotherListenerHasItsOwnProxiesAndNoneOfTheDefaultOnes() {
        Map<String, String> config = Map.of(
                TRUSTED,
                "10.0.0.0/8",
                "vidocq.chappe.listener.admin.proxy.trusted",
                "192.168.0.1",
                "vidocq.chappe.listener.admin.proxy.headers",
                "x-forwarded");

        assertEquals("X-Forwarded-* from 192.168.0.1", read(config, "admin").describe());
        assertEquals("Forwarded from 10.0.0.0/8", read(config, "default").describe());
        assertEquals(Optional.empty(), ProxySettings.ofListener(TestConfig.of(config), "metrics"));
    }

    @Test
    void theListenerKeysOfTheDefaultAndHttpsListenersAreRefused() {
        for (String name : new String[] {"default", "https"}) {
            String key = "vidocq.chappe.listener." + name + ".proxy.trusted";

            assertEquals(
                    key + " set, but the proxies of the default and https listeners are those of"
                            + " vidocq.http.proxy.*",
                    refused(Map.of(key, "10.0.0.0/8"), name));
        }
    }

    @Test
    void headersWithoutTrustedProxiesIsRefused() {
        assertEquals(
                HEADERS + " set, but no " + TRUSTED + ": the headers are read from the proxies it lists, such"
                        + " as 10.0.0.0/8, ::1",
                refused(Map.of(HEADERS, "x-forwarded"), "default"));
    }

    @Test
    void aStyleThatIsNeitherIsRefused() {
        assertEquals(
                HEADERS + " is one of forwarded, x-forwarded, got 'both'",
                refused(Map.of(TRUSTED, "::1", HEADERS, "both"), "default"));
        assertEquals(
                "vidocq.chappe.listener.admin.proxy.headers is one of forwarded, x-forwarded, got"
                        + " 'forwarded,x-forwarded'",
                refused(
                        Map.of(
                                "vidocq.chappe.listener.admin.proxy.trusted",
                                "::1",
                                "vidocq.chappe.listener.admin.proxy.headers",
                                "forwarded,x-forwarded"),
                        "admin"));
    }

    @Test
    void anUnknownKeyIsRefused() {
        assertEquals(
                "vidocq.http.proxy.trust is not a key of the trusted proxies: " + TRUSTED + ", " + HEADERS,
                refused(Map.of("vidocq.http.proxy.trust", "::1"), "default"));
    }

    @Test
    void anAddressThatIsNoneIsRefusedWithItsKey() {
        assertTrue(refused(Map.of(TRUSTED, "proxy.internal"), "default").startsWith(TRUSTED + ": 'proxy.internal'"));
        assertFalse(read(Map.of(TRUSTED, "10.0.0.0/8"), "default").trusted().trustsEveryAddress());
    }

    @Test
    void theProxiesAreReadFromEnvironmentVariables() {
        // The environment lists VIDOCQ_HTTP_PROXY_TRUSTED, never the dotted key: only a read finds it.
        TestConfig config = TestConfig.ofEnvironment(Map.of(
                "VIDOCQ_HTTP_PROXY_TRUSTED", "10.0.0.0/8",
                "VIDOCQ_CHAPPE_LISTENER_ADMIN_PROXY_TRUSTED", "192.168.0.1",
                "VIDOCQ_CHAPPE_LISTENER_ADMIN_PROXY_HEADERS", "x-forwarded"));

        assertEquals(
                "Forwarded from 10.0.0.0/8",
                ProxySettings.ofListener(config, "default").orElseThrow().describe());
        assertEquals(
                "X-Forwarded-* from 192.168.0.1",
                ProxySettings.ofListener(config, "admin").orElseThrow().describe());
    }

    @Test
    void aListenerKeyOfTheDefaultListenerInTheEnvironmentIsRefused() {
        TestConfig config = TestConfig.ofEnvironment(Map.of("VIDOCQ_CHAPPE_LISTENER_DEFAULT_PROXY_TRUSTED", "::1"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> ProxySettings.ofListener(config, "default"));
        assertTrue(e.getMessage().startsWith("vidocq.chappe.listener.default.proxy.trusted set"), e.getMessage());
    }

    private static ProxySettings read(Map<String, String> config, String listener) {
        return ProxySettings.ofListener(TestConfig.of(config), listener).orElseThrow();
    }

    private static String refused(Map<String, String> config, String listener) {
        TestConfig settings = TestConfig.of(config);
        return assertThrows(IllegalArgumentException.class, () -> ProxySettings.ofListener(settings, listener))
                .getMessage();
    }
}
