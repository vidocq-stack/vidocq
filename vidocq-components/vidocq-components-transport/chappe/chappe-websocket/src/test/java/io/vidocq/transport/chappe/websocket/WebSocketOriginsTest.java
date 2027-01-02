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
package io.vidocq.transport.chappe.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The origin policy of the native WebSocket routes (cross-site WebSocket hijacking). */
class WebSocketOriginsTest {

    private static final String LISTED = "https://admin.example.com, http://localhost:5173";

    @Test
    void noOriginIsAllowed() {
        assertTrue(WebSocketOrigins.sameOrigin().allows(null, "a:8080"));
    }

    @Test
    void theSameHostAndPortIsAllowed() {
        assertTrue(WebSocketOrigins.sameOrigin().allows("http://a:8080", "a:8080"));
    }

    @Test
    void theOriginOfATlsTerminatingProxyIsAllowedOnAConnectionItForwardsAsSecure() {
        assertTrue(WebSocketOrigins.sameOrigin().allows("https://app.example.com", "app.example.com", true));
    }

    @Test
    void theSchemeIsComparedByDefault() {
        var origins = WebSocketOrigins.sameOrigin();

        assertTrue(origins.requiresSameScheme());
        assertFalse(origins.allows("http://a:8443", "a:8443", true));
        assertFalse(origins.allows("https://a:8080", "a:8080", false));
        assertTrue(origins.allows("https://a:8443", "a:8443", true));
        assertTrue(origins.allows("http://a:8080", "a:8080", false));
    }

    @Test
    void theSchemeIsComparedByDefaultOfAParsedList() {
        var origins = WebSocketOrigins.parse(LISTED);

        assertTrue(origins.requiresSameScheme());
        assertFalse(origins.allows("http://a:8443", "a:8443", true));
        assertTrue(origins.allows("https://a:8443", "a:8443", true));
        assertTrue(origins.allows("http://localhost:5173", "a:8443", true));
        assertTrue(WebSocketOrigins.parse(" ").requiresSameScheme());
    }

    @Test
    void theTwoArgumentRuleLeavesTheSchemeAside() {
        var origins = WebSocketOrigins.sameOrigin();

        assertTrue(origins.allows("http://a:8443", "a:8443"));
        assertTrue(origins.allows("https://a:8443", "a:8443"));
    }

    @Test
    void hostAndPortOnlyLeavesTheSchemeAside() {
        var origins = WebSocketOrigins.sameOrigin().hostAndPortOnly();

        assertFalse(origins.requiresSameScheme());
        assertTrue(origins.allows("http://a:8443", "a:8443", true));
        assertTrue(origins.allows("https://a:8080", "a:8080", false));
        assertTrue(origins.allows("https://app.example.com", "app.example.com", false));
        assertFalse(origins.allows("http://evil.example", "a:8443", true));
    }

    @Test
    void hostAndPortOnlyLeavesTheOtherRulesSettingAndListAlone() {
        var origins =
                WebSocketOrigins.parse(LISTED).configuredBy("app.ws.origins").hostAndPortOnly();

        assertEquals("app.ws.origins", origins.setting());
        assertTrue(origins.allows(null, "a", true));
        assertTrue(origins.allows("http://localhost:5173", "a:8443", true));
        assertFalse(origins.allows("http://admin.example.com", "a:8443", true));
        assertFalse(origins.allows("null", "a", true));
        assertTrue(WebSocketOrigins.any().hostAndPortOnly().allows("http://evil.example", "a", true));
        assertTrue(origins.configuredBy("s").hostAndPortOnly().allows("http://a", "a", true));
    }

    @Test
    void hostAndPortOnlyDoesNotChangeTheInstanceItIsCalledOn() {
        var origins = WebSocketOrigins.sameOrigin();

        origins.hostAndPortOnly();

        assertTrue(origins.requiresSameScheme());
        assertFalse(origins.allows("http://a", "a", true));
    }

    @Test
    void requireSameSchemeTurnsTheSchemeCheckBackOn() {
        var origins = WebSocketOrigins.sameOrigin().hostAndPortOnly().requireSameScheme();

        assertTrue(origins.requiresSameScheme());
        assertFalse(origins.allows("http://a", "a", true));
    }

    @Test
    void hostAndPortOnlyKeepsTheNamedSchemeSwitchOfTheCheckItTurnsOff() {
        var origins = WebSocketOrigins.sameOrigin().requireSameScheme("app.ws.same-scheme");

        assertEquals("app.ws.same-scheme=false", origins.schemeSwitch());
        assertEquals(
                "app.ws.same-scheme=false",
                origins.hostAndPortOnly()
                        .requireSameScheme("app.ws.same-scheme")
                        .schemeSwitch());
    }

    @Test
    void requireSameSchemeRefusesAnHttpOriginOnASecureConnection() {
        var origins = WebSocketOrigins.sameOrigin().requireSameScheme();

        assertTrue(origins.requiresSameScheme());
        assertFalse(origins.allows("http://a:8443", "a:8443", true));
        assertFalse(origins.allows("http://a", "a", true));
        assertTrue(origins.allows("https://a:8443", "a:8443", true));
        assertTrue(origins.allows("https://a", "a", true));
    }

    @Test
    void requireSameSchemeRefusesAnHttpsOriginOnACleartextConnection() {
        var origins = WebSocketOrigins.sameOrigin().requireSameScheme();

        assertTrue(origins.allows("http://a:8080", "a:8080", false));
        assertFalse(origins.allows("https://a:8080", "a:8080", false));
        assertFalse(origins.allows("https://app.example.com", "app.example.com", false));
    }

    @Test
    void requireSameSchemeLeavesTheOtherRulesAlone() {
        var origins = WebSocketOrigins.parse(LISTED).requireSameScheme();

        assertTrue(origins.allows(null, "a:8443", true));
        assertTrue(origins.allows("http://localhost:5173", "a:8443", true));
        assertFalse(origins.allows("http://evil.example", "a:8443", true));
        assertTrue(WebSocketOrigins.any().requireSameScheme().allows("http://evil.example", "a", true));
    }

    @Test
    void requireSameSchemeKeepsTheSettingAndConfiguredByKeepsTheScheme() {
        var origins =
                WebSocketOrigins.parse(LISTED).configuredBy("app.ws.origins").requireSameScheme();
        assertEquals("app.ws.origins", origins.setting());

        var named = WebSocketOrigins.sameOrigin().requireSameScheme().configuredBy("s");
        assertTrue(named.requiresSameScheme());
        assertFalse(named.allows("http://a", "a", true));
    }

    @Test
    void theSchemeSwitchIsTheMethodUnlessASettingIsNamed() {
        assertEquals(
                "WebSocketOrigins.hostAndPortOnly()",
                WebSocketOrigins.sameOrigin().requireSameScheme().schemeSetting());
        var named = WebSocketOrigins.parse(LISTED)
                .requireSameScheme(" app.ws.same-scheme ")
                .configuredBy("o");
        assertTrue(named.requiresSameScheme());
        assertEquals("app.ws.same-scheme", named.schemeSetting());
        assertEquals("app.ws.same-scheme=false", named.schemeSwitch());
        assertEquals(
                "WebSocketOrigins.hostAndPortOnly()",
                WebSocketOrigins.sameOrigin().requireSameScheme().schemeSwitch());
        assertEquals("o", named.setting());
        var sameOrigin = WebSocketOrigins.sameOrigin();
        assertThrows(NullPointerException.class, () -> sameOrigin.requireSameScheme(null));
        assertThrows(IllegalArgumentException.class, () -> sameOrigin.requireSameScheme(" "));
        assertThrows(IllegalArgumentException.class, () -> sameOrigin.requireSameScheme("a\nb"));
    }

    /** The policy the Vidocq runtime gives its native routes by default: IPv6 literals and explicit default ports. */
    @Test
    void requireSameSchemeComparesIpv6LiteralsAndExplicitDefaultPorts() {
        var origins = WebSocketOrigins.sameOrigin().requireSameScheme("vidocq.websocket.require-same-scheme");

        assertTrue(origins.allows("https://[::1]:8443", "[::1]:8443", true));
        assertFalse(origins.allows("http://[::1]:8443", "[::1]:8443", true));
        assertTrue(origins.allows("https://a", "a:443", true));
        assertFalse(origins.allows("http://a", "a:443", true));
    }

    /** Only the server's own origin on the other scheme is a refusal the scheme decided. */
    @Test
    void aRefusalForTheSchemeIsTheServerOriginOnTheOtherScheme() {
        var origins = WebSocketOrigins.parse(LISTED).requireSameScheme();

        assertTrue(origins.refusesOnlyForTheScheme("http://a", "a", true));
        assertTrue(origins.refusesOnlyForTheScheme("https://a:8080", "a:8080", false));
        assertFalse(origins.refusesOnlyForTheScheme("https://a", "a", true));
        assertFalse(origins.refusesOnlyForTheScheme("http://evil.example", "a", true));
        assertFalse(origins.refusesOnlyForTheScheme(null, "a", true));
        assertTrue(WebSocketOrigins.sameOrigin().refusesOnlyForTheScheme("http://a", "a", true));
        assertFalse(WebSocketOrigins.sameOrigin().hostAndPortOnly().refusesOnlyForTheScheme("http://a", "a", true));
    }

    @Test
    void requireSameSchemeDoesNotChangeTheInstanceItIsCalledOn() {
        var origins = WebSocketOrigins.sameOrigin().hostAndPortOnly();

        origins.requireSameScheme();

        assertFalse(origins.requiresSameScheme());
        assertTrue(origins.allows("http://a", "a", true));
    }

    @Test
    void anotherPortIsRefused() {
        assertFalse(WebSocketOrigins.sameOrigin().allows("http://localhost:5173", "localhost:8080"));
    }

    @Test
    void theNullOriginIsRefused() {
        assertFalse(WebSocketOrigins.sameOrigin().allows("null", "a"));
    }

    @Test
    void aListedOriginIsAllowed() {
        var origins = WebSocketOrigins.parse(LISTED);

        assertTrue(origins.allows("https://admin.example.com", "a:8080"));
        assertTrue(origins.allows("http://localhost:5173", "a:8080"));
    }

    @Test
    void aListedOriginMustMatchItsScheme() {
        assertFalse(WebSocketOrigins.parse(LISTED).allows("http://admin.example.com", "a:8080"));
    }

    @Test
    void starAllowsAny() {
        var origins = WebSocketOrigins.parse("http://localhost:5173, *");

        assertTrue(origins.allowsAny());
        assertSame(WebSocketOrigins.any(), origins);
        assertTrue(origins.allows("http://evil.example", "a:8080"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x", "https://x/p", "x.example", "https://u@x"})
    void aMalformedEntryNamesIt(String entry) {
        var list = "http://localhost:5173, " + entry;

        var e = assertThrows(IllegalArgumentException.class, () -> WebSocketOrigins.parse(list));

        assertTrue(e.getMessage().contains(entry), e.getMessage());
    }

    /** Every entry is checked, a {@code *} does not skip the others, and a trailing slash is refused. */
    @ParameterizedTest
    @ValueSource(strings = {"*, ftp://x", "https://x/"})
    void aBadListThrows(String list) {
        assertThrows(IllegalArgumentException.class, () -> WebSocketOrigins.parse(list));
    }

    @Test
    void aListedOriginIsLowerCased() {
        var origins = WebSocketOrigins.parse("HTTPS://Admin.Example.COM");

        assertTrue(origins.allows("https://admin.example.com", "a:8080"));
    }

    @Test
    void theDefaultSettingNameIsTheRouteFactory() {
        assertEquals(
                "WebSocketRoutes.webSocket(pattern, handler, origins)",
                WebSocketOrigins.sameOrigin().setting());
        assertEquals(
                "WebSocketRoutes.webSocket(pattern, handler, origins)",
                WebSocketOrigins.any().setting());
        assertEquals(
                "WebSocketRoutes.webSocket(pattern, handler, origins)",
                WebSocketOrigins.parse(LISTED).setting());
    }

    @Test
    void configuredByNamesTheSetting() {
        assertEquals(
                "app.ws.origins",
                WebSocketOrigins.parse(LISTED).configuredBy("app.ws.origins").setting());
    }

    @Test
    void configuredByStripsTheName() {
        assertEquals(
                "app.ws.origins",
                WebSocketOrigins.any().configuredBy("  app.ws.origins ").setting());
    }

    @Test
    void configuredByKeepsThePolicy() {
        var sameOrigin = WebSocketOrigins.sameOrigin().configuredBy("s");
        assertTrue(sameOrigin.allows("http://a:8080", "a:8080"));
        assertFalse(sameOrigin.allows("http://evil.example", "a:8080"));
        assertFalse(sameOrigin.allowsAny());

        var any = WebSocketOrigins.parse("*").configuredBy("s");
        assertTrue(any.allows("http://evil.example", "a:8080"));
        assertTrue(any.allowsAny());

        var listed = WebSocketOrigins.parse(LISTED).configuredBy("s");
        assertTrue(listed.allows("http://localhost:5173", "a:8080"));
        assertTrue(listed.allows("https://admin.example.com", "a:8080"));
        assertFalse(listed.allows("http://evil.example", "a:8080"));
        assertFalse(listed.allowsAny());
    }

    @Test
    void configuredByDoesNotChangeTheInstanceItIsCalledOn() {
        var origins = WebSocketOrigins.parse(LISTED);

        var named = origins.configuredBy("app.ws.origins");

        assertEquals("WebSocketRoutes.webSocket(pattern, handler, origins)", origins.setting());
        assertEquals("app.ws.origins", named.setting());
    }

    @Test
    void configuredByRefusesNull() {
        var origins = WebSocketOrigins.any();
        assertThrows(NullPointerException.class, () -> origins.configuredBy(null));
    }

    @Test
    void configuredByRefusesABlankName() {
        var origins = WebSocketOrigins.any();
        assertThrows(IllegalArgumentException.class, () -> origins.configuredBy(" "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.ws\norigins", "app.ws\rorigins", "app.ws\torigins", "app.ws\u007Forigins"})
    void configuredByRefusesAControlCharacter(String setting) {
        var origins = WebSocketOrigins.any();
        assertThrows(IllegalArgumentException.class, () -> origins.configuredBy(setting));
    }
}
