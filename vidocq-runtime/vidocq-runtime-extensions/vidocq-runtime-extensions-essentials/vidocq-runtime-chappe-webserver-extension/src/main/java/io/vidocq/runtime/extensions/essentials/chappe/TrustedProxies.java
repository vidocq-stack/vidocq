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

/**
 * The proxies a listener trusts to say who the client is: the addresses and CIDR ranges of
 * {@code vidocq.http.proxy.trusted}, such as {@code 10.0.0.0/8, 192.168.1.10, ::1}.
 *
 * <p>Only IP literals are read: a host name is refused, since resolving it would let whoever answers the DNS
 * decide who is trusted. An IPv4 range never holds an IPv6 address, nor the reverse; an IPv4-mapped IPv6 address
 * ({@code ::ffff:10.0.0.1}) is the IPv4 address it maps.
 */
final class TrustedProxies {

    private final List<Range> ranges;

    private TrustedProxies(List<Range> ranges) {
        this.ranges = List.copyOf(ranges);
    }

    /**
     * Reads a comma-separated list of addresses and CIDR ranges.
     *
     * @param key   the configuration key the list comes from, named in the errors
     * @param value the list
     * @throws IllegalArgumentException when the list is empty, or an entry is not an IP literal with an optional
     *         prefix length that fits its family
     */
    static TrustedProxies parse(String key, String value) {
        List<Range> ranges = new ArrayList<>();
        for (String entry : ForwardedHeader.cut(value, ',')) {
            ranges.add(Range.parse(key, entry));
        }
        if (ranges.isEmpty()) {
            throw new IllegalArgumentException(key + " names no address: it is a comma-separated list of addresses"
                    + " and CIDR ranges, such as 10.0.0.0/8, ::1");
        }
        return new TrustedProxies(ranges);
    }

    /** Whether {@code address} is one of the trusted proxies; {@code false} for {@code null}. */
    boolean contains(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] bytes = address.getAddress();
        for (Range range : ranges) {
            if (range.contains(bytes)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a range holds every address of its family ({@code 0.0.0.0/0}, {@code ::/0}): anyone is trusted. */
    boolean trustsEveryAddress() {
        return ranges.stream().anyMatch(range -> range.prefix == 0);
    }

    /** The ranges as the configuration wrote them, for the startup report: {@code 10.0.0.0/8, ::1}. */
    String describe() {
        return String.join(", ", ranges.stream().map(range -> range.text).toList());
    }

    /** One address or CIDR range. */
    private static final class Range {

        private final byte[] network;
        private final int prefix;
        private final String text;

        private Range(byte[] network, int prefix, String text) {
            this.network = network;
            this.prefix = prefix;
            this.text = text;
        }

        static Range parse(String key, String entry) {
            int slash = entry.indexOf('/');
            String literal = slash < 0 ? entry : entry.substring(0, slash);
            InetAddress address = ForwardedHeader.address(literal);
            if (address == null) {
                throw new IllegalArgumentException(key + ": '" + entry + "' is not an IP address or a CIDR range,"
                        + " such as 10.0.0.0/8, 192.168.1.10 or ::1 (a host name is not read)");
            }
            byte[] bytes = address.getAddress();
            int bits = bytes.length * 8;
            int prefix = slash < 0 ? bits : prefixLength(key, entry, entry.substring(slash + 1), bits);
            return new Range(bytes, prefix, entry);
        }

        private static int prefixLength(String key, String entry, String raw, int bits) {
            try {
                int prefix = Integer.parseInt(raw);
                if (prefix >= 0 && prefix <= bits && !raw.startsWith("+")) {
                    return prefix;
                }
            } catch (NumberFormatException _) {
                // reported below
            }
            throw new IllegalArgumentException(key + ": the prefix length of '" + entry + "' is 0 to " + bits);
        }

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            int whole = prefix / 8;
            for (int i = 0; i < whole; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xff << (8 - rest) & 0xff;
            return (address[whole] & mask) == (network[whole] & mask);
        }
    }
}
