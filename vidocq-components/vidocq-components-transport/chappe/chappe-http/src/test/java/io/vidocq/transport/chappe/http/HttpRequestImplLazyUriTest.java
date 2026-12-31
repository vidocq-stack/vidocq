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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vidocq.transport.chappe.api.HttpMethod;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code java.net.URI} parsing is the costly part of a request's identity, and most consumers
 * only need the raw path and query: the URI is built on the first {@code uri()} call only.
 */
class HttpRequestImplLazyUriTest {

    /** A target {@code URI.create} rejects (a space, a pipe, braces): only {@code uri()} may fail on it. */
    private static final String UNPARSEABLE = "/a b|{c}?q=x y";

    @Test
    void pathAndQueryNeverBuildTheUri() {
        var request = request(UNPARSEABLE);
        assertEquals("/a b|{c}", request.path());
        assertEquals("q=x y", request.query());
        assertEquals("x y", request.queryParams().get("q"));
        assertThrows(IllegalArgumentException.class, request::uri, "the URI is built on demand");
    }

    @Test
    void theUriIsStillBuiltThroughTheHost() {
        var request = request("/items?id=3");
        assertEquals("http://example.org:8080/items?id=3", request.uri().toString());
        assertEquals("/items", request.path());
        assertEquals("id=3", request.query());
    }

    @Test
    void anOriginFormWithoutHostKeepsItsRawTarget() {
        var request = new HttpRequestImpl();
        request.setRawUri("/plain");
        assertEquals("/plain", request.uri().toString());
        request.reset();
        assertEquals("/", request.uri().toString());
        assertEquals("/", request.path());
        assertNull(request.query());
    }

    /**
     * A {@code Host} that is not {@code host[:port]} (the connections refuse it, BUG-20261205-86) never takes part
     * in the URI: its {@code /}, {@code ?} or {@code #} would move the path of {@code uri()} away from
     * {@code path()}, the one the router matched.
     */
    @ParameterizedTest
    @ValueSource(strings = {"x/public?", "x/public#", "x?", "user@x", "x:80/public?"})
    void aHostThatIsNotAnAuthorityNeverMovesThePathOfTheUri(String host) {
        var request = new HttpRequestImpl();
        request.setRawUri("/admin/secret");
        request.addHeader("Host", host);
        assertEquals("/admin/secret", request.path());
        assertEquals("/admin/secret", request.uri().getRawPath());
        assertNull(request.uri().getRawQuery());
        assertNull(request.uri().getRawFragment());
    }

    /**
     * {@code //admin/public} is an origin-form path (RFC 9112 §3.2.1): without a host, {@code java.net.URI} read
     * {@code admin} as its authority and {@code /public} as its path (BUG-20261205-86).
     */
    @ParameterizedTest
    @NullAndEmptySource
    void aPathThatStartsWithTwoSlashesNamesNoAuthority(String host) {
        var request = withHost("//admin/public?q=1", host);
        assertNull(request.uri().getRawAuthority());
        assertEquals("//admin/public", request.uri().getRawPath());
        assertEquals("q=1", request.uri().getRawQuery());
        assertEquals("//admin/public", request.path());
    }

    @Test
    void aPathThatStartsWithTwoSlashesStaysThePathAfterTheHost() {
        var uri = request("//admin/public").uri();
        assertEquals("example.org:8080", uri.getRawAuthority());
        assertEquals("//admin/public", uri.getRawPath());
    }

    /**
     * The parsers refuse these targets; a request filled by other means still never gets a scheme, an authority or a
     * fragment out of them: its URI keeps the whole target in its path.
     */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "example.org")
    void aTargetOfNoFormStaysAPath(String host) {
        var scheme = withHost("javascript:/admin", host).uri();
        assertEquals(host == null || host.isEmpty() ? null : "http", scheme.getScheme());
        assertEquals("/javascript:/admin", scheme.getRawPath());

        var fragment = withHost("/admin#/public", host).uri();
        assertNull(fragment.getRawFragment());
        assertEquals("/admin#/public", fragment.getPath());
    }

    @Test
    void anAsteriskNamesTheServerAlone() {
        var request = withHost("*", "example.org");
        request.setMethod(HttpMethod.OPTIONS);
        assertEquals("http://example.org", request.uri().toString());
        var bare = withHost("*", null);
        bare.setMethod(HttpMethod.OPTIONS);
        assertEquals("*", bare.uri().toString());
    }

    @Test
    void anAuthorityFormIsTheAuthorityOfTheUri() {
        var request = withHost("example.com:443", "example.com:443");
        request.setMethod(HttpMethod.CONNECT);
        assertEquals("example.com:443", request.uri().getRawAuthority());
        assertEquals("", request.uri().getRawPath());
    }

    /**
     * An absolute-form target names its own path (RFC 9112 §3.2.2): {@code path()}, what the router matches, is the
     * path of {@code uri()}, never the whole URI. It used to be {@code http://x/public}, which only a catch-all
     * route matched, while a filter reading {@code uri()} saw {@code /public} (BUG-20261209-119).
     */
    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {
                "http://x/public?/admin, /public, /admin",
                "HTTPS://h.example:8443/a/b?q=1, /a/b, q=1",
                "http://h.example, /, null",
                "http://h.example?q, /, q",
                "http://h.example//admin/public, //admin/public, null"
            })
    void anAbsoluteFormTargetGivesThePathOfItsUri(String target, String path, String query) {
        var request = withHost(target, "other.example");
        assertEquals(path, request.path());
        assertEquals(query, request.query());
        assertEquals(path, request.pathInfo());
        assertEquals(path, request.uri().getRawPath());
        assertEquals(query, request.uri().getRawQuery());
    }

    /** A target that only starts like an absolute-form, and that the parsers refuse, stays a path as before. */
    @Test
    void aTargetThatIsNoAbsoluteFormKeepsItsRawPath() {
        assertEquals(
                "http://a@evil.example/admin",
                withHost("http://a@evil.example/admin", null).path());
    }

    private static HttpRequestImpl withHost(String target, String host) {
        var request = new HttpRequestImpl();
        request.setRawUri(target);
        if (host != null) request.addHeader("Host", host);
        return request;
    }

    private static HttpRequestImpl request(String target) {
        var request = new HttpRequestImpl();
        request.setRawUri(target);
        request.addHeader("Host", "example.org:8080");
        return request;
    }
}
