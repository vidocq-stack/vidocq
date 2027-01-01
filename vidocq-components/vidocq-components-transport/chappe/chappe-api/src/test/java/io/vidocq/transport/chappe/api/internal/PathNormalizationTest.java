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
package io.vidocq.transport.chappe.api.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The path of a request resolved once, before the router picks a route: its {@code .} and {@code ..} segments
 * removed (RFC 3986 §5.2.4) and its empty segments folded, so that a route, a mount, a filter and a static file all
 * see one spelling of it (BUG-20261219-43).
 */
class PathNormalizationTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/",
                "/a",
                "/a/",
                "/a/b?q=/../x//y",
                "/a..b/c..d/.../.x/x./..x",
                "/;jsessionid=1",
                "/a;jsessionid=1/b",
                "/%2ehidden/a%2eb/%2e%2e%2e",
                "/a b|{c}",
                "/a/%2Fb"
            })
    void aPathWithoutDotOrEmptySegmentIsKeptAsItCame(String target) {
        assertSame(target, PathNormalization.normalize(target));
    }

    @ParameterizedTest
    @CsvSource({
        "/public/../admin, /admin",
        "/public/../admin/x?q=/../y, /admin/x?q=/../y",
        "//admin/x, /admin/x",
        "/./admin/x, /admin/x",
        "/a/./b/, /a/b/",
        "/a/b/.., /a/",
        "/a/b/., /a/b/",
        "/a//, /a/",
        "/a/b/../../c, /c",
        "/a/.., /",
        "/., /",
        "//, /",
        "///a?, /a?",
        "/api/admin/../users/42, /api/users/42",
        "/a/b;x/../c, /a/c",
        "/a//./b, /a/b",
        "/a/b//, /a/b/"
    })
    void dotAndEmptySegmentsAreResolved(String target, String normalized) {
        assertEquals(normalized, PathNormalization.normalize(target));
    }

    /**
     * A {@code ..} that would climb above the root, a dot segment in a form a front proxy or a file system may read as
     * one while it is not a plain {@code .} or {@code ..} between two {@code /} (percent-encoded dots, path parameters,
     * an encoded slash or a backslash), and a {@code ..} after an empty segment, or after a segment of path parameters
     * alone, which a Servlet container reads as empty: containers remove either that segment or the one before it
     * (Servlet 6.1 §3.5.2 counts it among the suspicious sequences). All are refused, never guessed.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "/a/;x/../b",
                "/x/;a/../admin/secret",
                "/;x/..",
                "/a//../b",
                "//../a",
                "/a//./../b",
                "/a/;x/./../b",
                "/..",
                "/../a",
                "/a/../..",
                "/a/../../b",
                "/a/%2e%2e/b",
                "/a/%2E/b",
                "/a/.%2e/b",
                "/a/%2e./b",
                "/a/%2e",
                "/a/..;x/b",
                "/a/.;x",
                "/a%2f..%2fb",
                "/a%2F..",
                "/a\\..\\b",
                "/a/..%5cb",
                "/a/.%5Cb"
            })
    void whatCannotBeResolvedWithinTheRootIsRefused(String target) {
        assertNull(PathNormalization.normalize(target));
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "h.example:443", "http://h.example"})
    void aTargetWithoutAPathIsLeftToItsForm(String target) {
        assertSame(target, PathNormalization.normalize(target));
    }

    /**
     * The routing key drops the path parameters of each segment and decodes the escapes of unreserved characters, as
     * a Servlet container reads the path; any other escape is kept.
     */
    @ParameterizedTest
    @CsvSource({
        "/admin;x/secret, /admin/secret",
        "/;x/admin/secret, /admin/secret",
        "/%61dmin/secret, /admin/secret",
        "/%41%7a%30%2D%2e%5F%7E/x, /Az0-._~/x",
        "/a/;jsessionid=1, /a/",
        "/;x, /",
        "/a;x/b;y/, /a/b/",
        "/a%2Fb/%20/%zz/%4/%e9, /a%2Fb/%20/%zz/%4/%E9",
        "/a%2fb, /a%2Fb",
        "/admin%40x, /admin@x",
        "/a%3bb, /a%3Bb",
        "/caf%c3%a9, /caf%C3%A9",
        "/caf%C3%A9, /caf%C3%A9",
        "/a%2, /a%2",
        "/x%6, /x%6"
    })
    void theRoutingKeyReadsThePathAsAServletContainerDoes(String path, String key) {
        assertEquals(key, PathNormalization.routingKey(path));
    }

    /**
     * A {@code %} that starts no escape is kept in the routing key as it came; when the characters that follow it in
     * the key are two hex digits, one of them or both decoded from an escape, the key would be read as an escape the
     * path never held ({@code %%32e} is {@code %2e}). The key is then no fixed point, and the path is refused.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/%%32e%%32e/x", "/a/%%32%65", "/%2%65", "/a%%32F/b", "/%%34%31", "/x;p/%%32e"})
    void aRoutingKeyThatWouldHoldAnEscapeThePathDidNotIsRefused(String path) {
        assertNull(PathNormalization.routingKey(path));
    }

    @ParameterizedTest
    @CsvSource({"/%%zz, /%%zz", "/%%32/x, /%2/x", "/a%%2532e, /a%%2532e", "/%%32x, /%2x"})
    void aPercentThatStartsNoEscapeStaysOneWhenWhatFollowsItIsNoEscape(String path, String key) {
        assertEquals(key, PathNormalization.routingKey(path));
    }

    /** Every sub-delimiter but the semicolon, and the colon and the at sign, is decoded, in either case. */
    @Test
    void theEscapesOfTheSubDelimitersAreDecodedButTheSemicolon() {
        assertEquals("/a:b,+=&!$'()*@", PathNormalization.routingKey("/a%3Ab%2C%2b%3d%26%21%24%27%28%29%2A%40"));
        assertEquals("/a%3B", PathNormalization.routingKey("/a%3b"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/a/b/", "/a.b/c-d_e~f"})
    void aPathWithoutParametersOrEscapesIsItsOwnRoutingKey(String path) {
        assertSame(path, PathNormalization.routingKey(path));
    }
}
