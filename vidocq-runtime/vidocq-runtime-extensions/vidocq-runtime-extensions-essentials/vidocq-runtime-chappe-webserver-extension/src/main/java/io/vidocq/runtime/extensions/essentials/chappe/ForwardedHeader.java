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

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The {@code Forwarded} header (RFC 7239), and the node syntax it shares with {@code X-Forwarded-For}.
 *
 * <p>The header is a list of elements, one per proxy the request went through, the nearest last:
 * {@code for=192.0.2.43;proto=https;host=example.com, for="[2001:db8::17]:4711"}. Each proxy says, of the hop before
 * it, who it was ({@code for}), over which scheme it came ({@code proto}) and which host it asked for
 * ({@code host}); {@code by} and the extensions are read over.
 *
 * <p>The elements are cut at each comma and the parameters at each semicolon, <em>quoted or not</em>. A client
 * writes the left of the header and a proxy appends to it: a parser that followed the quotes would let a client
 * open one and swallow what the trusted proxy appended, so that the whole header is dropped and the client's address
 * with it. No node, scheme or host holds a comma or a semicolon, so nothing valid is lost. An element that cannot
 * be read is {@link Element#MALFORMED}: it names nobody, and the elements after it are still read.
 */
final class ForwardedHeader {

    static final String NAME = "Forwarded";

    private static final int MAX_PORT = 65_535;

    /**
     * Who a hop was: an address and a port, or nobody the runtime can name.
     *
     * @param address   the address, {@code null} for {@code unknown}, an obfuscated identifier ({@code _hidden}) or
     *                  a value that is no address
     * @param port      the port, {@code 0} when none is given or it is obfuscated
     * @param malformed whether the value was neither an address, {@code unknown} nor an obfuscated identifier
     */
    record Node(InetAddress address, int port, boolean malformed) {

        /** {@code unknown}, or an obfuscated identifier: the proxy chose not to say. */
        static final Node UNKNOWN = new Node(null, 0, false);
        /** A value that is no node. */
        static final Node MALFORMED = new Node(null, 0, true);

        /**
         * Reads a node: {@code 192.0.2.43}, {@code 192.0.2.43:47011}, {@code [2001:db8::17]},
         * {@code [2001:db8::17]:4711}, {@code unknown}, {@code _hidden}, and the bare {@code 2001:db8::17} that
         * {@code X-Forwarded-For} carries. Never resolves a name.
         */
        static Node parse(String raw) {
            String value = raw.trim();
            if (value.equalsIgnoreCase("unknown") || value.startsWith("_")) {
                return UNKNOWN;
            }
            String literal = value;
            String port = null;
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0 || (close + 1 < value.length() && value.charAt(close + 1) != ':')) {
                    return MALFORMED;
                }
                literal = value.substring(1, close);
                port = close + 1 < value.length() ? value.substring(close + 2) : null;
                if (literal.indexOf(':') < 0) {
                    return MALFORMED;
                }
            } else if (value.indexOf(':') >= 0 && value.indexOf(':') == value.lastIndexOf(':')) {
                // one colon: an IPv4 address and its port; several: a bare IPv6 address
                literal = value.substring(0, value.indexOf(':'));
                port = value.substring(value.indexOf(':') + 1);
            }
            InetAddress literalAddress = ForwardedHeader.address(literal);
            return literalAddress == null ? MALFORMED
                    : new Node(literalAddress, port == null ? 0 : port(port), false);
        }

        /** The port, {@code 0} for an obfuscated one ({@code _port}) or anything that is not a port. */
        private static int port(String raw) {
            if (raw.isEmpty() || raw.length() > 5 || !allMatch(raw, c -> c >= '0' && c <= '9')) {
                return 0;
            }
            int port = Integer.parseInt(raw);
            return port <= MAX_PORT ? port : 0;
        }
    }

    /**
     * What one proxy said of the hop before it.
     *
     * @param node  who the hop was, {@link Node#UNKNOWN} without a {@code for} parameter
     * @param proto the value of {@code proto}, or {@code null}; not checked
     * @param host  the value of {@code host}, or {@code null}; not checked
     */
    record Element(Node node, String proto, String host) {

        /** An element that could not be read: it names nobody. */
        static final Element MALFORMED = new Element(Node.MALFORMED, null, null);
    }

    private ForwardedHeader() {}

    /**
     * Reads the elements of the header, in order: the nearest proxy wrote the last one.
     *
     * @param lines the values of the header, one per header line
     */
    static List<Element> parse(List<String> lines) {
        List<Element> elements = new ArrayList<>();
        for (String line : lines) {
            for (String element : cut(line, ',')) {
                elements.add(element(element));
            }
        }
        return elements;
    }

    private static Element element(String text) {
        String node = null;
        String proto = null;
        String host = null;
        for (String pair : cut(text, ';')) {
            int equals = pair.indexOf('=');
            String value = equals < 1 ? null : unquote(pair.substring(equals + 1).trim());
            if (value == null) {
                return Element.MALFORMED;
            }
            switch (pair.substring(0, equals).trim().toLowerCase(Locale.ROOT)) {
                case "for" -> {
                    if (node != null) {
                        return Element.MALFORMED;
                    }
                    node = value;
                }
                case "proto" -> {
                    if (proto != null) {
                        return Element.MALFORMED;
                    }
                    proto = value;
                }
                case "host" -> {
                    if (host != null) {
                        return Element.MALFORMED;
                    }
                    host = value;
                }
                default -> {
                    // by, and the extensions: nothing the runtime reads
                }
            }
        }
        return new Element(node == null ? Node.UNKNOWN : Node.parse(node), proto, host);
    }

    /**
     * The value of a parameter: a token as it is, a quoted string without its quotes and its backslashes.
     *
     * @return the value, {@code null} when it is empty or its quotes do not pair
     */
    private static String unquote(String value) {
        if (value.isEmpty()) {
            return null;
        }
        if (value.charAt(0) != '"') {
            return value.indexOf('"') < 0 ? value : null;
        }
        StringBuilder out = new StringBuilder(value.length());
        int i = 1;
        while (i < value.length() && value.charAt(i) != '"') {
            if (value.charAt(i) == '\\') {
                i++;
            }
            if (i < value.length()) {
                out.append(value.charAt(i));
            }
            i++;
        }
        // the closing quote ends the value
        return i == value.length() - 1 ? out.toString() : null;
    }

    /**
     * An IP literal as an address, without any name resolution: a dotted quad, or an IPv6 address without its
     * brackets.
     *
     * @return the address, {@code null} when {@code literal} is not one
     */
    static InetAddress address(String literal) {
        boolean v6 = literal.indexOf(':') >= 0;
        boolean plausible = v6 ? allMatch(literal, ForwardedHeader::isIpv6Char) : isDottedQuad(literal);
        if (!plausible) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(literal);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    /** Four runs of digits: {@code InetAddress} also reads {@code 10.1} and {@code 167772161}, which no proxy writes. */
    private static boolean isDottedQuad(String literal) {
        int dots = 0;
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == '.') {
                dots++;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return dots == 3;
    }

    private static boolean isIpv6Char(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
    }

    private static boolean allMatch(String s, java.util.function.IntPredicate test) {
        return s.chars().allMatch(test);
    }

    /** The parts of {@code text} between each {@code separator}, trimmed, the empty ones left out. */
    static List<String> cut(String text, char separator) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        while (start <= text.length()) {
            int next = text.indexOf(separator, start);
            int end = next < 0 ? text.length() : next;
            String part = text.substring(start, end).trim();
            if (!part.isEmpty()) {
                parts.add(part);
            }
            start = end + 1;
        }
        return parts;
    }
}
