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
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.http.TooManyParametersException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BUG-20261206-108: the query string and the body together give at most
 * {@link RequestLimits#maxParameterCount()} parameters; beyond, the first getParameter* call throws
 * and the parameters that went over are dropped whole, as a form body above maxFormBodySize is.
 */
class RequestParameterCountTest {

    private final VidocqServletContext ctx = new VidocqServletContext("/");

    private HttpServletRequestImpl form(String query, String body) {
        byte[] bytes = body.getBytes(US_ASCII);
        var headers = Headers.builder().add("Host", "localhost")
                .add("Content-Type", "application/x-www-form-urlencoded")
                .add("Content-Length", Integer.toString(bytes.length)).build();
        return new HttpServletRequestImpl(new RequestBodyStateTest.FakeRequest(HttpMethod.POST, query, headers,
                Body.of(new ByteArrayInputStream(bytes))), ctx, "/", "/f", null);
    }

    private HttpServletRequestImpl get(String query) {
        return new HttpServletRequestImpl(new RequestBodyStateTest.FakeRequest(HttpMethod.GET, query,
                Headers.of("Host", "localhost"), Body.empty()), ctx, "/", "/f", null);
    }

    private static String pairs(int count) {
        return IntStream.range(0, count).mapToObj(i -> "p" + i + "=v").collect(Collectors.joining("&"));
    }

    @Test
    void aFormBodyThatTakesTheCountAboveTheLimitIsRefusedOnceThenLeavesTheQueryString() throws Exception {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(3));
        var req = form("q=1", "a=1&b=2&c=3");
        var e = assertThrows(TooManyParametersException.class, () -> req.getParameter("a"));
        assertInstanceOf(IllegalStateException.class, e, "getParameter* refuses with IllegalStateException");
        assertTrue(e.getMessage().contains("maxParameterCount (3)"), e.getMessage());
        assertEquals("1", req.getParameter("q"), "the query string is still there");
        assertNull(req.getParameter("a"), "no retry: the refused body stays refused");
        assertEquals(Map.of("q", 1), req.getParameterMap().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, x -> x.getValue().length)));
        assertEquals(-1, req.getInputStream().read(), "the body belongs to the container");
    }

    @Test
    void theQueryStringAndTheBodyAtTheLimitAreAccepted() {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(3));
        var req = form("q=1", "a=1&a=2");
        assertEquals("1", req.getParameter("q"));
        assertArrayEquals(new String[] {"1", "2"}, req.getParameterValues("a"));
    }

    @Test
    void everyValueCountsNotOnlyEveryName() {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(3));
        var req = form(null, "a=1&a=2&a=3&a=4");
        assertThrows(TooManyParametersException.class, () -> req.getParameter("a"));
        assertNull(req.getParameter("a"));
    }

    @Test
    void aQueryStringAboveTheLimitIsRefusedOnceThenGivesNoParameterAtAll() {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(3));
        var req = get("a=1&b=2&c=3&d=4");
        assertThrows(TooManyParametersException.class, req::getParameterMap);
        assertEquals(Map.of(), req.getParameterMap(), "no partial view of the query string");
        assertNull(req.getParameter("a"));
        assertEquals("a=1&b=2&c=3&d=4", req.getQueryString(), "the raw query string stays readable");
    }

    @Test
    void aRefusedQueryStringLeavesTheBodyUnread() throws Exception {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(1));
        var req = form("a=1&b=2", "c=3");
        assertThrows(TooManyParametersException.class, () -> req.getParameter("c"));
        assertNull(req.getParameter("c"));
        assertEquals('c', req.getInputStream().read(), "the body is still the application's");
    }

    @Test
    void emptyPairsAreNotParameters() {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(1));
        var req = form("&&", "&&a=1&&&=x&");
        assertEquals("1", req.getParameter("a"));
        assertEquals(1, req.getParameterMap().size());
    }

    @Test
    void aMalformedPairStillCounts() {
        // The pair is skipped, but its decoding was tried: the limit bounds that work too.
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(1));
        var req = form(null, "%zz=1&a=2");
        assertThrows(TooManyParametersException.class, () -> req.getParameter("a"));
    }

    @Test
    void minusOneLiftsTheLimit() {
        ctx.setRequestLimits(RequestLimits.DEFAULTS.withMaxParameterCount(-1));
        assertEquals(5000, form(pairs(2000), pairs(5000)).getParameterMap().size());
    }

    @Test
    void theDefaultLimitIsAThousandParameters() {
        assertEquals(1000, form("q=1", pairs(999)).getParameterMap().size());
        var over = form("q=1", pairs(1000));
        assertThrows(TooManyParametersException.class, () -> over.getParameter("p0"));
        assertEquals("1", over.getParameter("q"));
    }

    @Test
    void valuesAndOrderAreUnchanged() {
        var req = form("x=%C3%A9&y", "b=2&a=1&b=3&c=");
        assertEquals("é", req.getParameter("x"), "the query string is UTF-8");
        assertEquals("", req.getParameter("y"));
        assertEquals("", req.getParameter("c"));
        assertArrayEquals(new String[] {"2", "3"}, req.getParameterValues("b"));
        assertEquals(java.util.List.of("x", "y", "b", "a", "c"),
                java.util.Collections.list(req.getParameterNames()));
    }
}
