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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What an async request reads once its exchange ended ({@link HttpServletRequestImpl#keepOwnCopy()}):
 * its own request, whatever chappe's recycled request holds then, or, when no copy could be taken, a
 * request whose reads fail; the end of the exchange never throws (BUG-20261205-87).
 */
class RequestAfterTheExchangeTest {

    /** Chappe's HTTP/1.1 request, which chappe recycles for the next request of the connection. */
    private static final class RecycledRequest implements Request {
        private HttpMethod method = HttpMethod.GET;
        private String path = "/own";
        private Headers headers = Headers.of("Authorization", "Bearer alice");
        private final Map<String, String> pathParams;

        RecycledRequest(Map<String, String> pathParams) {
            this.pathParams = pathParams;
        }

        /** The next request of the connection is parsed into this object. */
        void recycle() {
            method = HttpMethod.POST;
            path = "/next";
            headers = Headers.of("Authorization", "Bearer bob-token");
        }

        @Override public HttpMethod method() { return method; }
        @Override public URI uri() { return URI.create("http://localhost" + path); }
        @Override public String path() { return path; }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public Headers headers() { return headers; }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return pathParams; }
        @Override public Map<String, String> queryParams() { return Map.of(); }
    }

    private static HttpServletRequestImpl asyncRequest(RecycledRequest chappe) {
        var req = new HttpServletRequestImpl(chappe, new VidocqServletContext("/"), "/", "/own", null);
        req.bindResponse(new HttpServletResponseImpl());
        req.startAsync();
        return req;
    }

    @Test
    void anAsyncRequestReadsItsOwnRequestOnceChappeRecycledIt() {
        var chappe = new RecycledRequest(Map.of());
        var req = asyncRequest(chappe);

        req.keepOwnCopy();
        chappe.recycle();

        assertEquals("GET", req.getMethod());
        assertEquals("/own", req.getRequestURI());
        assertEquals("Bearer alice", req.getHeader("Authorization"));
    }

    @Test
    void aCopyThatFailsLeavesARequestWhoseReadsFailAndNeverThrowsAtTheEndOfTheExchange() {
        var withNull = new HashMap<String, String>();
        withNull.put("id", null); // Map.copyOf refuses it: the copy fails
        var chappe = new RecycledRequest(withNull);
        var req = asyncRequest(chappe);

        assertDoesNotThrow(req::keepOwnCopy);
        chappe.recycle();

        assertThrows(IllegalStateException.class, req::getMethod);
        assertThrows(IllegalStateException.class, () -> req.getHeader("Authorization"));
        // What the container still asks once the pipeline ended reads the connection, not the request.
        assertFalse(assertDoesNotThrow(req::needsInputHandBack));
        assertDoesNotThrow(req::handBackInput);
    }
}
