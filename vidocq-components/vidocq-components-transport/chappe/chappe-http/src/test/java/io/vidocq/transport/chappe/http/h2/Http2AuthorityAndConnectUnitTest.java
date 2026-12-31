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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The authority of an HTTP/2 request (RFC 9113 §8.3.1, §8.5): an {@code :authority} or a {@code host} that is present
 * is never empty, whatever {@code :scheme} declares, since the request is served over the connection's {@code http}
 * or {@code https} (BUG-20261210-44); a request carries {@code :scheme}, but a {@code CONNECT}, which carries
 * {@code :authority} alone, without {@code :scheme} nor {@code :path}, and reaches the handler as over HTTP/1.1
 * (BUG-20261210-45).
 */
@Timeout(60)
class Http2AuthorityAndConnectUnitTest {

    private static final String AUTHORITY = ":authority";
    private static final String METHOD = ":method";
    private static final String PATH = ":path";
    private static final String HOST = "host";
    private static final String GET = "GET";
    private static final String CONNECT = "CONNECT";
    private static final String TARGET = "example.com:443";

    private final AtomicReference<Request> served = new AtomicReference<>();

    /** Records the request; a CONNECT is answered 405, as a router without a CONNECT route answers it. */
    private Response handle(Request request) {
        served.set(request);
        return request.method() == HttpMethod.CONNECT ? Response.of(StatusCode.METHOD_NOT_ALLOWED) : Response.ok();
    }

    /**
     * An empty {@code :authority} or {@code host} is refused whatever {@code :scheme} declares: the request is served
     * over the connection's scheme. {@code none} stands for a field the request does not carry.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
            nullValues = "none",
            value = {
                "empty :authority over http,           http,  '',        none",
                "empty :authority over https,          https, '',        none",
                "empty :authority over HTTPS,          HTTPS, '',        none",
                "empty host without :authority,        https, none,      ''",
                "empty host beside an :authority,      http,  localhost, ''",
                "empty :authority of a declared ftp,   ftp,   '',        none",
                "empty :authority of a declared urn,   urn,   '',        none",
                "empty host of a declared ftp,         ftp,   none,      ''"
            })
    void anEmptyAuthorityOrHostIsRefused(String name, String scheme, String authority, String host) {
        byte[] head = host == null ? request(GET, scheme, authority) : request(GET, scheme, authority, HOST, host);
        var frames = exchange(this::handle, 1, headers(1, true, head));

        assertEquals("400", status(frames, 1), name);
        assertNull(served.get(), "the handler must not run");
    }

    /** A request other than a {@code CONNECT} without {@code :scheme} is malformed, its authority empty or not. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
            nullValues = "none",
            value = {
                "an :authority,       localhost, none",
                "an empty :authority, '',        none",
                "an empty host,       none,      ''"
            })
    void aRequestWithoutSchemeIsMalformed(String name, String authority, String host) {
        var fields = new ArrayList<>(List.of(METHOD, GET, PATH, "/"));
        if (authority != null) fields.addAll(List.of(AUTHORITY, authority));
        if (host != null) fields.addAll(List.of(HOST, host));
        var frames = exchange(this::handle, 0, headers(1, true, block(fields.toArray(String[]::new))));

        assertMalformed(frames);
    }

    @Test
    void aConnectReachesTheHandler() {
        var frames = exchange(this::handle, 1, headers(1, true, block(METHOD, CONNECT, AUTHORITY, TARGET)));

        assertEquals("405", status(frames, 1));
        assertNull(first(frames, TYPE_RST_STREAM), "a CONNECT is no malformed request");
        Request request = served.get();
        assertNotNull(request);
        assertEquals(HttpMethod.CONNECT, request.method());
        assertEquals(TARGET, request.uri().getRawAuthority());
        assertEquals(TARGET, request.headers().firstOrNull(HOST));
    }

    @Test
    void aConnectWithoutPortIsRefused() {
        var frames = exchange(this::handle, 1, headers(1, true, block(METHOD, CONNECT, AUTHORITY, "example.com")));

        assertEquals("400", status(frames, 1));
        assertNull(served.get());
    }

    @Test
    void aConnectWithoutAuthorityIsMalformed() {
        var frames = exchange(this::handle, 0, headers(1, true, block(METHOD, CONNECT)));

        assertMalformed(frames);
    }

    @Test
    void aConnectWithAPathIsMalformed() {
        var frames = exchange(this::handle, 0, headers(1, true, block(METHOD, CONNECT, AUTHORITY, TARGET, PATH, "/")));

        assertMalformed(frames);
    }

    @Test
    void aConnectWithASchemeIsMalformed() {
        var frames = exchange(
                this::handle, 0, headers(1, true, block(METHOD, CONNECT, ":scheme", "https", AUTHORITY, TARGET)));

        assertMalformed(frames);
    }

    @Test
    void aLowerCaseConnectStillNeedsAPath() {
        var frames = exchange(this::handle, 0, headers(1, true, block(METHOD, "connect", AUTHORITY, TARGET)));

        assertMalformed(frames);
    }

    private void assertMalformed(List<Frame> frames) {
        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset, "the stream is reset");
        assertEquals(1, reset.streamId());
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
        assertNull(served.get());
    }
}
