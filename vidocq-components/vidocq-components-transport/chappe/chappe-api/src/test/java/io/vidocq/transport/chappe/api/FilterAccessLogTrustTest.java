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
package io.vidocq.transport.chappe.api;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The access log believes a forwarding header only from a proxy the caller names: none is trusted by default. */
class FilterAccessLogTrustTest {

    private static final Headers FORWARDED = Headers.builder()
            .add("X-Forwarded-For", "203.0.113.9")
            .add("X-Forwarded-User", "alice")
            .build();

    private static String logged(List<String> cidrs, String peer, boolean withList) throws Exception {
        List<String> lines = new ArrayList<>();
        Handler handler = (withList ? Filter.accessLog(lines::add, cidrs) : Filter.accessLog(lines::add))
                .apply(_ -> Response.ok("ok"));
        handler.handle(new PeerRequest(new InetSocketAddress(InetAddress.getByName(peer), 40_000), FORWARDED));
        return lines.getFirst();
    }

    @Test
    void noProxyIsTrustedWithoutAList() throws Exception {
        assertTrue(logged(List.of(), "10.1.2.3", false).startsWith("10.1.2.3 - - "));
        assertTrue(logged(List.of(), "127.0.0.1", false).startsWith("127.0.0.1 - - "));
        assertTrue(logged(List.of(), "10.1.2.3", true).startsWith("10.1.2.3 - - "));
    }

    @Test
    void aPeerOfTheListIsTrustedAndTheOthersAreNot() throws Exception {
        assertTrue(logged(List.of("10.0.0.0/8"), "10.1.2.3", true).startsWith("203.0.113.9 - alice "));
        assertTrue(logged(List.of("10.0.0.0/8"), "192.168.1.1", true).startsWith("192.168.1.1 - - "));
    }

    @Test
    void anInvalidCidrIsRefused() {
        var cidrs = List.of("10.0.0.0/33");
        assertThrows(IllegalArgumentException.class, () -> Filter.accessLog(System.out::println, cidrs));
    }

    private record PeerRequest(InetSocketAddress remoteAddress, Headers headers) implements Request {
        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public URI uri() {
            return URI.create("http://test/");
        }

        @Override
        public String path() {
            return "/";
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
    }
}
