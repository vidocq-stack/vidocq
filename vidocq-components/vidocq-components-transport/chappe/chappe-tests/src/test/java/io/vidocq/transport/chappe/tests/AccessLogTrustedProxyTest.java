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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * {@link Filter#accessLog}: forwarding headers ({@code X-Forwarded-For}, {@code X-Real-IP},
 * {@code X-Forwarded-User}, {@code Gap-Auth}) are honored only from a trusted proxy, one of the CIDRs the
 * caller declares and none by default, and logged values are escaped so one
 * request cannot forge extra fields in the log line (security audit F-03 / F-10).
 */
class AccessLogTrustedProxyTest {

    /** The proxies of these tests: the loopback and the 10.0.0.0/8 network. */
    private static final List<String> TRUSTED = List.of("127.0.0.0/8", "10.0.0.0/8");

    private static Filter trusting(List<String> lines) {
        return Filter.accessLog(lines::add, TRUSTED);
    }

    @Test
    void xForwardedForIsHonoredFromALoopbackPeer() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));

        h.handle(req(
                peer("127.0.0.1"),
                "/",
                Headers.builder()
                        .add("X-Forwarded-For", "203.0.113.9, 10.0.0.1")
                        .build()));

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("203.0.113.9 - "), lines.getFirst());
    }

    @Test
    void xForwardedForIsIgnoredFromAPublicPeer() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));

        h.handle(req(
                peer("203.0.113.50"),
                "/",
                Headers.builder()
                        .add("X-Forwarded-For", "198.51.100.7")
                        .add("X-Real-IP", "198.51.100.8")
                        .build()));

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("203.0.113.50 - "), lines.getFirst());
        assertFalse(lines.getFirst().contains("198.51.100.7"), lines.getFirst());
        assertFalse(lines.getFirst().contains("198.51.100.8"), lines.getFirst());
    }

    /** No proxy is trusted without a list: a loopback, private or link-local peer gets its own address in the log. */
    @ParameterizedTest(name = "[{index}] peer {0}")
    @CsvSource({"127.0.0.1", "::1", "10.1.2.3", "192.168.1.20", "172.16.0.9", "169.254.1.1", "fe80::1", "fd00::5"})
    void noForwardingHeaderIsBelievedWithoutADeclaredProxy(String ip) throws Exception {
        List<String> lines = new ArrayList<>();
        Headers forged = Headers.builder()
                .add("X-Forwarded-For", "203.0.113.9")
                .add("X-Real-IP", "203.0.113.8")
                .add("X-Forwarded-User", "mallory")
                .add("Gap-Auth", "mallory")
                .build();
        String address = peer(ip).getAddress().getHostAddress();

        Filter.accessLog(lines::add).apply(_ -> Response.ok("ok")).handle(req(peer(ip), "/", forged));
        Filter.accessLog(lines::add, List.of()).apply(_ -> Response.ok("ok")).handle(req(peer(ip), "/", forged));

        assertEquals(2, lines.size());
        for (String line : lines) {
            assertTrue(line.startsWith(address + " - - "), line);
            assertFalse(line.contains("203.0.113") || line.contains("mallory"), line);
        }
    }

    @Test
    void xForwardedForIsHonoredFromACustomTrustedCidr() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = Filter.accessLog(lines::add, List.of("10.0.0.0/8")).apply(_ -> Response.ok("ok"));

        h.handle(req(
                peer("10.1.2.3"),
                "/",
                Headers.builder().add("X-Forwarded-For", "203.0.113.9").build()));

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("203.0.113.9 - "), lines.getFirst());
    }

    @Test
    void xForwardedForIsIgnoredWhenThePeerIsOutsideTheCustomCidr() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = Filter.accessLog(lines::add, List.of("10.0.0.0/8")).apply(_ -> Response.ok("ok"));

        h.handle(req(
                peer("192.0.2.10"),
                "/",
                Headers.builder().add("X-Forwarded-For", "203.0.113.9").build()));

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("192.0.2.10 - "), lines.getFirst());
    }

    @Test
    void forwardedUserIsHonoredFromATrustedPeerOnly() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler trusted = trusting(lines).apply(_ -> Response.ok("ok"));
        trusted.handle(req(
                peer("127.0.0.1"),
                "/",
                Headers.builder().add("X-Forwarded-User", "yann@example.com").build()));
        Handler untrusted = trusting(lines).apply(_ -> Response.ok("ok"));
        untrusted.handle(req(
                peer("203.0.113.50"),
                "/",
                Headers.builder().add("Gap-Auth", "mallory@example.com").build()));

        assertEquals(2, lines.size());
        assertTrue(lines.get(0).startsWith("127.0.0.1 - yann@example.com "), lines.get(0));
        assertTrue(lines.get(1).startsWith("203.0.113.50 - - "), lines.get(1));
        assertFalse(lines.get(1).contains("mallory"), lines.get(1));
    }

    @Test
    void quotesBackslashesAndControlCharsInThePathAreEscaped() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));
        String evilPath = "/a\"b\\c\nd\te";

        h.handle(req(peer("203.0.113.50"), evilPath, Headers.empty()));

        assertEquals(1, lines.size());
        String line = lines.getFirst();
        assertFalse(line.contains("\n"), "raw newline must never reach the log: " + line);
        assertFalse(line.contains("\t"), "raw tab must never reach the log: " + line);
        assertTrue(line.contains("/a\\\"b\\\\c\\u000ad\\u0009e"), line);
    }

    /** The CLF shape of a line: host, ident, user, then the real timestamp; no field forged in between. */
    private static final java.util.regex.Pattern CLF_LINE = java.util.regex.Pattern.compile(
            "^\\S+ - \\S+ \\[\\d{2}/\\w{3}/\\d{4}:\\d{2}:\\d{2}:\\d{2} \\+0000] \"GET [^\"]* HTTP/1\\.1\" 200 \\d+ \\d+ms$");

    /** C1 control NEL, built so the source holds no such character. */
    private static final String NEL = String.valueOf((char) 0x85);

    /** U+2028 LINE SEPARATOR, built so the source holds no such character. */
    private static final String LINE_SEPARATOR = String.valueOf((char) 0x2028);

    /**
     * The address logged for a request from a trusted peer ({@code 127.0.0.1}, default trust): {@code xff} holds the
     * {@code X-Forwarded-For} lines, separated by {@code |}, empty for none; {@code xRealIp} is empty for none.
     */
    @ParameterizedTest(name = "[{index}] X-Forwarded-For={0} X-Real-IP={1} -> {2}")
    @CsvSource(delimiter = ';', emptyValue = "", nullValues = "NONE", textBlock = """
            # A proxy appends the address it saw: what the client sent stands to the left of it.
            198.51.100.66, 203.0.113.9, 10.0.0.7 ; NONE ; 203.0.113.9
            # Several lines are one list: a proxy may add its own line after the client's one.
            198.51.100.66 | 203.0.113.9, 10.0.0.7 ; NONE ; 203.0.113.9
            # Every entry is a trusted proxy: the leftmost one is the client.
            10.0.0.5, 10.0.0.6 ; NONE ; 10.0.0.5
            # An entry that is not an address stops the walk at the proxy to its right, or at the peer.
            evil - forged, 10.0.0.6 ; NONE ; 10.0.0.6
            x - y ; NONE ; 127.0.0.1
            '203.0.113.9, ' ; NONE ; 127.0.0.1
            # A port is left out; a port that is not one makes the entry no address.
            203.0.113.9:5678 ; NONE ; 203.0.113.9
            '[2001:db8::1]:443, 10.0.0.7:80' ; NONE ; 2001:db8:0:0:0:0:0:1
            203.0.113.9:http ; NONE ; 127.0.0.1
            203.0.113.9:123456 ; NONE ; 127.0.0.1
            203.0.113.9: ; NONE ; 127.0.0.1
            # IPv6: bare, in brackets, and malformed brackets.
            2001:db8::2 ; NONE ; 2001:db8:0:0:0:0:0:2
            ' [2001:DB8::1] ' ; NONE ; 2001:db8:0:0:0:0:0:1
            [2001:db8::1 ; NONE ; 127.0.0.1
            [2001:db8::1]x ; NONE ; 127.0.0.1
            [2001:db8::1]:x ; NONE ; 127.0.0.1
            [] ; NONE ; 127.0.0.1
            # Without X-Forwarded-For, X-Real-IP when it is an address, with or without a port.
            NONE ; 203.0.113.10 ; 203.0.113.10
            NONE ; 203.0.113.10:443 ; 203.0.113.10
            NONE ; x - y ; 127.0.0.1
            '  ' ; 203.0.113.10 ; 203.0.113.10
            NONE ; NONE ; 127.0.0.1
            """)
    void theForwardedClientAddress(String xff, String xRealIp, String expected) throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));
        var headers = Headers.builder();
        if (xff != null) {
            for (String line : xff.split("\\|", -1)) {
                headers.add("X-Forwarded-For", line);
            }
        }
        if (xRealIp != null) {
            headers.add("X-Real-IP", xRealIp);
        }

        h.handle(req(peer("127.0.0.1"), "/", headers.build()));

        assertTrue(lines.getFirst().startsWith(expected + " - "), lines.getFirst());
    }

    @Test
    void noPeerAddressIsLoggedAsADash() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));

        h.handle(req(
                null,
                "/",
                Headers.builder().add("X-Forwarded-For", "203.0.113.9").build()));

        assertTrue(lines.getFirst().startsWith("- - - "), lines.getFirst());
    }

    @Test
    void theRightmostUntrustedEntryIsFoundAcrossAnExplicitProxyChain() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = Filter.accessLog(lines::add, List.of("192.0.2.0/24")).apply(_ -> Response.ok("ok"));

        h.handle(req(
                peer("192.0.2.5"),
                "/",
                Headers.builder()
                        .add("X-Forwarded-For", "198.51.100.66, 203.0.113.9, 192.0.2.7")
                        .build()));

        assertTrue(lines.getFirst().startsWith("203.0.113.9 - "), lines.getFirst());
    }

    @Test
    void aPeerOutsideTheListIsNotTrustedWhateverItsAddressRange() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = Filter.accessLog(lines::add, List.of("10.0.0.0/8")).apply(_ -> Response.ok("ok"));
        Headers forged = Headers.builder()
                .add("X-Forwarded-For", "203.0.113.9")
                .add("X-Forwarded-User", "mallory")
                .build();

        h.handle(req(peer("127.0.0.1"), "/", forged));
        h.handle(req(peer("192.168.1.20"), "/", forged));
        h.handle(req(peer("169.254.1.1"), "/", forged));

        assertTrue(lines.get(0).startsWith("127.0.0.1 - - "), lines.get(0));
        assertTrue(lines.get(1).startsWith("192.168.1.20 - - "), lines.get(1));
        assertTrue(lines.get(2).startsWith("169.254.1.1 - - "), lines.get(2));
    }

    @Test
    void aForwardedUserCannotForgeTheFieldsOfItsLine() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));

        for (String user : List.of(
                "alice [01/Jan/2000:00:00:00 +0000] \"GET /admin HTTP/1.1\" 200 1 1ms",
                "alice" + NEL + "bob",
                "alice" + LINE_SEPARATOR + "bob",
                "alice\tbob",
                "a\"b\\c")) {
            h.handle(req(
                    peer("127.0.0.1"),
                    "/",
                    Headers.builder().add("X-Forwarded-User", user).build()));
        }

        assertEquals(5, lines.size());
        for (String line : lines) {
            assertTrue(CLF_LINE.matcher(line).matches(), line);
            assertTrue(line.chars().allMatch(c -> c >= 0x20 && c <= 0x7E), line);
        }
        assertTrue(lines.get(0).startsWith("127.0.0.1 - alice\\u0020[01/Jan/2000"), lines.get(0));
        assertTrue(lines.get(1).startsWith("127.0.0.1 - alice\\u0085bob "), lines.get(1));
        assertTrue(lines.get(4).startsWith("127.0.0.1 - a\\\"b\\\\c "), lines.get(4));
    }

    @Test
    void c1ControlsAndLineSeparatorsInThePathAreEscaped() throws Exception {
        List<String> lines = new ArrayList<>();
        Handler h = trusting(lines).apply(_ -> Response.ok("ok"));

        h.handle(req(peer("203.0.113.50"), "/a" + NEL + "b" + LINE_SEPARATOR + "c", Headers.empty()));

        String line = lines.getFirst();
        assertTrue(line.chars().allMatch(c -> c >= 0x20 && c <= 0x7E), line);
        assertTrue(line.contains("\"GET /a\\u0085b\\u2028c HTTP/1.1\""), line);
    }

    private static InetSocketAddress peer(String ip) throws Exception {
        return new InetSocketAddress(InetAddress.getByName(ip), 51234);
    }

    private static Request req(InetSocketAddress remote, String path, Headers headers) {
        return new Request() {
            @Override
            public HttpMethod method() {
                return HttpMethod.GET;
            }

            @Override
            public URI uri() {
                return URI.create("http://test" + path);
            }

            @Override
            public String path() {
                return path;
            }

            @Override
            public String query() {
                return null;
            }

            @Override
            public HttpVersion version() {
                return HttpVersion.HTTP_1_1;
            }

            @Override
            public Headers headers() {
                return headers;
            }

            @Override
            public Body body() {
                return Body.empty();
            }

            @Override
            public Map<String, String> pathParams() {
                return Map.of();
            }

            @Override
            public Map<String, String> queryParams() {
                return Map.of();
            }

            @Override
            public InetSocketAddress remoteAddress() {
                return remote;
            }
        };
    }
}
