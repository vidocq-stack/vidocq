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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;

import io.vidocq.transport.chappe.api.settings.ForwardedHeader.Element;
import io.vidocq.transport.chappe.api.settings.ForwardedHeader.Node;

import org.junit.jupiter.api.Test;

/** The {@code Forwarded} header of RFC 7239 and its nodes, without sockets. */
class ForwardedHeaderTest {

    @Test
    void anElementNamesTheClientItsSchemeAndItsHost() {
        List<Element> elements = parse("for=192.0.2.43;proto=https;host=example.com;by=203.0.113.60");

        assertEquals(List.of(new Element(node("192.0.2.43", 0), "https", "example.com")), elements);
    }

    @Test
    void theParameterNamesIgnoreCaseAndTheSpacesAroundTheSeparators() {
        assertEquals(
                List.of(new Element(node("192.0.2.43", 0), "http", null)), parse("  For=192.0.2.43 ; PROTO=http  "));
    }

    @Test
    void aQuotedStringLosesItsQuotesAndItsBackslashes() {
        assertEquals(
                List.of(new Element(node("192.0.2.43", 0), "https", "example.com:8443")),
                parse("for=\"192.0.2.43\";proto=\"https\";host=\"exam\\ple.com:8443\""));
    }

    @Test
    void anIpv6NodeIsBracketedAndQuotedWithOrWithoutAPort() {
        assertEquals(node("::1", 443), parse("for=\"[::1]:443\"").getFirst().node());
        assertEquals(
                node("2001:db8:cafe::17", 4711),
                parse("For=\"[2001:db8:cafe::17]:4711\"").getFirst().node());
        assertEquals(
                node("2001:db8::17", 0),
                parse("for=\"[2001:db8::17]\"").getFirst().node());
    }

    @Test
    void anIpv4NodeMayCarryAPort() {
        assertEquals(
                node("192.0.2.43", 47011),
                parse("for=\"192.0.2.43:47011\"").getFirst().node());
    }

    @Test
    void anObfuscatedOrUnknownNodeNamesNobody() {
        assertEquals(Node.UNKNOWN, parse("for=_hidden").getFirst().node());
        assertEquals(Node.UNKNOWN, parse("for=\"_gazonk\"").getFirst().node());
        assertEquals(Node.UNKNOWN, parse("for=unknown").getFirst().node());
        assertEquals(Node.UNKNOWN, parse("for=UNKNOWN").getFirst().node());
        // an element that says only the scheme
        assertEquals(
                new Element(Node.UNKNOWN, "https", null), parse("proto=https").getFirst());
    }

    @Test
    void anObfuscatedPortIsNoPort() {
        assertEquals(
                node("192.0.2.43", 0),
                parse("for=\"192.0.2.43:_port\"").getFirst().node());
        assertEquals(
                node("2001:db8::17", 0),
                parse("for=\"[2001:db8::17]:_port\"").getFirst().node());
        assertEquals(
                node("192.0.2.43", 0),
                parse("for=\"192.0.2.43:99999\"").getFirst().node());
    }

    @Test
    void theHopsAreInTheOrderTheProxiesWroteThem() {
        List<Element> elements = parse("for=192.0.2.43, for=198.51.100.17;proto=https , for=\"[2001:db8::1]\"");

        assertEquals(
                List.of(node("192.0.2.43", 0), node("198.51.100.17", 0), node("2001:db8::1", 0)),
                elements.stream().map(Element::node).toList());
        assertEquals("https", elements.get(1).proto());
    }

    @Test
    void severalHeaderLinesAreOneList() {
        List<Element> elements = ForwardedHeader.parse(List.of("for=192.0.2.43", "for=198.51.100.17, for=10.0.0.1"));

        assertEquals(
                List.of(node("192.0.2.43", 0), node("198.51.100.17", 0), node("10.0.0.1", 0)),
                elements.stream().map(Element::node).toList());
    }

    @Test
    void anEmptyHeaderOrElementIsNoElement() {
        assertEquals(List.of(), parse(""));
        assertEquals(List.of(), parse(" , ,"));
        assertEquals(1, parse("for=192.0.2.43;").size());
    }

    @Test
    void anElementThatCannotBeReadNamesNobodyAndTheOthersAreStillRead() {
        for (String broken : List.of(
                "for",
                "=192.0.2.43",
                "for=",
                "for=\"192.0.2.43",
                "for=192.0.2.43\"",
                "for=\"a\"b\"",
                "for=192.0.2.43;for=192.0.2.44",
                "proto=http;proto=https",
                "host=a;host=b",
                "garbage")) {
            List<Element> elements = parse(broken + ", for=198.51.100.17;proto=https");

            assertEquals(Element.MALFORMED, elements.getFirst(), broken);
            assertEquals(new Element(node("198.51.100.17", 0), "https", null), elements.getLast(), broken);
        }
    }

    @Test
    void aQuoteTheClientLeftOpenDoesNotSwallowWhatTheProxyAppended() {
        // The client sent for=evil;host=" and the proxy appended its own element.
        List<Element> elements = parse("for=203.0.113.9;host=\", for=198.51.100.17;proto=https;host=example.com");

        assertEquals(2, elements.size());
        assertEquals(Element.MALFORMED, elements.getFirst());
        assertEquals(new Element(node("198.51.100.17", 0), "https", "example.com"), elements.getLast());
    }

    @Test
    void aNodeThatIsNoAddressIsMalformed() {
        for (String value : List.of(
                "example.com",
                "localhost",
                "10.1",
                "167772161",
                "1.2.3.4.5",
                "256.1.1.1",
                "[192.0.2.43]",
                "[::1",
                "[::1]443",
                "::g",
                "fe80::1%eth0",
                "")) {
            Node node = Node.parse(value);

            assertTrue(node.malformed(), value);
            assertNull(node.address(), value);
        }
    }

    @Test
    void xForwardedForCarriesBareIpv6Addresses() {
        assertEquals(node("2001:db8::17", 0), Node.parse("2001:db8::17"));
        assertEquals(node("::1", 0), Node.parse(" ::1 "));
        assertFalse(Node.parse("192.0.2.43").malformed());
    }

    @Test
    void anAddressIsNeverResolved() {
        assertNull(ForwardedHeader.address("example.com"));
        assertNull(ForwardedHeader.address("a:b"));
        assertEquals("192.0.2.43", ForwardedHeader.address("192.0.2.43").getHostAddress());
    }

    private static List<Element> parse(String header) {
        return ForwardedHeader.parse(List.of(header));
    }

    private static Node node(String address, int port) {
        return new Node(InetAddress.ofLiteral(address), port, false);
    }
}
