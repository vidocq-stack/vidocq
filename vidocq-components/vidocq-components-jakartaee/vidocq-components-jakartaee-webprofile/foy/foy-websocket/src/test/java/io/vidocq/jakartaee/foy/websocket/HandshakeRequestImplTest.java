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
package io.vidocq.jakartaee.foy.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.websocket.Extension;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class HandshakeRequestImplTest {

    private static final String HOST = "Host";
    private static final String AUTHORITY = "localhost:8080";
    private static final Map<String, String> LOCALHOST = Map.of(HOST, AUTHORITY);

    /** A handshake request stub answering only the methods {@link HandshakeRequestImpl} reads. */
    private static HttpServletRequest request(Map<String, String> headers) {
        return request(headers, "/chat", "", "/chat", null, null);
    }

    /**
     * A handshake request stub whose raw request URI is {@code rawUri} and whose matched path is the context path,
     * the servlet path and the path info.
     */
    private static HttpServletRequest request(Map<String, String> headers, String rawUri, String contextPath,
                                              String servletPath, String pathInfo, String query) {
        return (HttpServletRequest) Proxy.newProxyInstance(HandshakeRequestImplTest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getHeader" -> headers.get((String) args[0]);
                    case "getHeaderNames" -> Collections.enumeration(headers.keySet());
                    case "getHeaders" -> {
                        String v = headers.get((String) args[0]);
                        yield Collections.enumeration(v == null ? List.of() : List.of(v));
                    }
                    case "getRequestURI" -> rawUri;
                    case "getContextPath" -> contextPath;
                    case "getServletPath" -> servletPath;
                    case "getPathInfo" -> pathInfo;
                    case "getQueryString" -> query;
                    case "getUserPrincipal" -> null;
                    case "isSecure" -> false;
                    case "getLocalAddr" -> null;
                    case "getParameterMap" -> Map.of("id", new String[] {"1", "2"});
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static List<String> offeredNames(String extensions) {
        var request = new HandshakeRequestImpl(request(Map.of(
                HOST, AUTHORITY, "Sec-WebSocket-Extensions", extensions)), Map.of());
        return request.requestedExtensions().stream().map(Extension::getName).toList();
    }

    @Test
    void offeredExtensionsKeepTheirNameAndParameters() {
        var request = new HandshakeRequestImpl(request(Map.of(HOST, AUTHORITY,
                "Sec-WebSocket-Extensions", "permessage-deflate; client_max_window_bits, x-webkit")), Map.of());

        List<Extension> offers = request.requestedExtensions();

        assertEquals(List.of("permessage-deflate", "x-webkit"), offers.stream().map(Extension::getName).toList());
        assertEquals("client_max_window_bits", offers.get(0).getParameters().get(0).getName());
    }

    @Test
    void theParametersAreTheOnesOfTheQueryThenOfThePath() {
        var request = new HandshakeRequestImpl(request(LOCALHOST), Map.of("id", "3", "room", "blue"));

        assertEquals(Map.of("id", List.of("1", "2", "3"), "room", List.of("blue")), request.getParameterMap());
        assertEquals(Map.of("id", List.of("1", "2")), request.queryParameters());
    }

    /** BUG-20261210-15: the URI carries the path the container matched and authorized, not the raw target. */
    @Test
    void theRequestUriIsBuiltFromTheMatchedPath() {
        var request = new HandshakeRequestImpl(request(LOCALHOST,
                "/ctx/push/admin;x=1/../chat", "/ctx", "/push", "/chat", "id=1"), Map.of());

        assertEquals(URI.create("ws://localhost:8080/ctx/push/chat?id=1"), request.getRequestURI());
    }

    @Test
    void theMatchedPathIsPercentEncodedForTheUri() {
        var request = new HandshakeRequestImpl(request(LOCALHOST,
                "/push/caf%C3%A9%20%3B%3F%23%25%2B", "", "/push/café ;?#%+", null, null), Map.of());

        URI uri = request.getRequestURI();

        assertEquals("/push/caf%C3%A9%20%3B%3F%23%25+", uri.getRawPath());
        assertEquals("/push/café ;?#%+", uri.getPath());
        assertNull(uri.getRawQuery());
    }

    @Test
    void anOfferWithoutANameIsIgnored() {
        assertEquals(List.of(), offeredNames(";"));
        assertEquals(List.of(), offeredNames("; a=b"));
        assertEquals(List.of("x-webkit"), offeredNames(";, x-webkit"));
    }
}
