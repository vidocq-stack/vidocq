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
package io.vidocq.jakartaee.cassini.internal.context;

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code UriInfo} builds the absolute request URI from the {@code Host} header when the transport hands over a path
 * only. The header is the client's: anything other than {@code host[:port]} in it (a path, a query, a fragment,
 * user information) would become part of the URIs the application reads, and of the links it writes from them.
 */
class CassiniUriInfoHostTest {

    /** A transport that hands over the request target as it came, a path and a query, and the headers of the client. */
    private static URI requestUriWithHost(String host) {
        CassiniHttpExchange exchange = (CassiniHttpExchange) Proxy.newProxyInstance(
                CassiniUriInfoHostTest.class.getClassLoader(), new Class<?>[] {CassiniHttpExchange.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "requestUri" -> URI.create("/orders?id=1");
                    case "isSecure" -> false;
                    case "firstHeader" -> "Host".equalsIgnoreCase((String) args[0]) ? host : null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new CassiniUriInfo(exchange, "", Map.of()).getRequestUri();
    }

    @Test
    void aHostThatIsAHostAndAPortIsUsed() {
        assertEquals("http://shop.example:8080/orders?id=1", requestUriWithHost("shop.example:8080").toString());
        assertEquals("http://my_service/orders?id=1", requestUriWithHost("my_service").toString());
        assertEquals("http://[::1]:8080/orders?id=1", requestUriWithHost("[::1]:8080").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example/x?y=1#z", "evil.example#frag", "user:pw@evil.example", "evil.example?a=b",
            "evil.example\\x", "evil.example:80:90", "evil.example:port", "a b"})
    void aHostThatHoldsMoreThanAHostAndAPortIsNotUsed(String host) {
        URI uri = requestUriWithHost(host);

        assertEquals("/orders", uri.getPath(), uri.toString());
        assertEquals("id=1", uri.getRawQuery(), uri.toString());
        assertEquals(null, uri.getRawFragment(), uri.toString());
        assertEquals(null, uri.getUserInfo(), uri.toString());
        assertEquals("127.0.0.1", uri.getHost(), "the address of the listener stands in for the header");
    }
}
