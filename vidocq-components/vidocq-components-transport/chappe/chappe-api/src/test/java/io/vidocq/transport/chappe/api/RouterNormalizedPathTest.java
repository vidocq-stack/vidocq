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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The router normalizes the path once, before it picks a route: routes, stripping mounts and the not-found handler
 * see the normalized path in {@code path()}, {@code pathInfo()} and {@code uri()}; a mount that keeps its prefix gets
 * the request as it came; a path that does not resolve within the root is refused before any filter (BUG-20261219-43).
 */
class RouterNormalizedPathTest {

    private final AtomicInteger filtered = new AtomicInteger();

    private Router router() {
        Filter count = next -> request -> {
            filtered.incrementAndGet();
            return next.handle(request);
        };
        return Router.builder()
                .filter(count)
                .get("/public/*", request -> Response.ok(describe("public", request)))
                .mount("/raw", request -> Response.ok(describe("raw", request)), false)
                .mount("/strip", request -> Response.ok(describe("strip", request)))
                .notFound(request -> Response.builder()
                        .status(StatusCode.NOT_FOUND)
                        .body(describe("none", request))
                        .build())
                .build();
    }

    private static String describe(String handler, Request request) {
        return handler + "|" + request.path() + "|" + request.pathInfo() + "|" + request.uri();
    }

    @ParameterizedTest
    @CsvSource(
            delimiterString = " -> ",
            value = {
                "http://h.example/admin/../public/x?a=/../b -> public|/public/x|/public/x|http://h.example/public/x?a=/../b",
                "/public/.//x -> public|/public/x|/public/x|/public/x",
                "/raw/../strip/./a -> strip|/a|/a|/strip/a",
                "/public/../raw//a -> raw|/public/../raw//a|/public/../raw//a|/public/../raw//a",
                "/raw/x/../../nowhere -> none|/nowhere|/nowhere|/nowhere",
                "/public;v=1/%78 -> public|/public/x|/public/x|/public/x",
                "/%72aw;v=1/a -> raw|/%72aw;v=1/a|/%72aw;v=1/a|/%72aw;v=1/a"
            })
    void eachHandlerSeesThePathItIsMeantTo(String target, String expected) throws Exception {
        assertEquals(expected, body(router().handle(new TargetRequest(target))));
    }

    /**
     * A Servlet container mounted twice, keeping its prefix: under a guarded {@code /admin} group and at {@code /}. A
     * path parameter or an escaped unreserved character in the path, which the container drops or decodes before it
     * maps the request, does not take the request past the group's filter: the router chooses the mount on the path
     * read the same way. The filter sees that path; the container alone gets the path as it came.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {"/admin/secret", "/admin;x/secret", "/;x/admin/secret", "/%61dmin/secret", "/a%64min/./secret"})
    void aContainerMountedUnderAGuardedGroupIsReachedThroughItsFilterOnly(String path) throws Exception {
        var seen = new StringBuilder();
        Filter requireLogin = next -> request -> {
            seen.append(request.path()).append('|').append(request.uri().getRawPath());
            return "login".equals(request.query()) ? next.handle(request) : Response.of(StatusCode.UNAUTHORIZED);
        };
        Handler container = request -> Response.ok("container|" + request.path() + "|" + request.pathInfo() + "|"
                + request.uri().getRawPath() + "|" + request.query());
        var router = Router.builder()
                .group("/admin", admin -> admin.filter(requireLogin).mount("/", container, false))
                .mount("/", container, false)
                .build();

        assertEquals(401, router.handle(new TargetRequest(path)).status().code(), path);
        assertEquals("/admin/secret|/admin/secret", seen.toString());

        var admitted = router.handle(new TargetRequest(path + "?login"));
        assertEquals("container|" + path + "|" + path + "|" + path + "|login", body(admitted));
    }

    @Test
    void aPathWithNothingToResolveReachesTheRouteAsItCame() throws Exception {
        var request = new TargetRequest("http://h.example/public/x");
        var seen = new Request[1];
        Router.builder()
                .get("/public/x", r -> {
                    seen[0] = r;
                    return Response.ok("x");
                })
                .build()
                .handle(request);
        assertSame(request, seen[0]);
    }

    @Test
    void theUriOfTheNormalizedRequestIsBuiltOnce() throws Exception {
        var seen = new Request[1];
        Router.builder()
                .get("/a", r -> {
                    seen[0] = r;
                    return Response.ok("a");
                })
                .build()
                .handle(new TargetRequest("/./a"));
        assertSame(seen[0].uri(), seen[0].uri());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/..",
                "/raw/../../x",
                "/x/;a/../admin/secret",
                "/x//../admin/secret",
                "/raw/%2e%2e/x",
                "/public/..;x/y",
                "/public%2f..%2fx",
                "/users/a%2F.",
                "/users/a%2F.."
            })
    void whatDoesNotResolveIsRefusedBeforeAnyFilter(String target) throws Exception {
        var response = router().handle(new TargetRequest(target));
        assertEquals(400, response.status().code());
        assertEquals(0, filtered.get(), "no filter runs");
    }

    private static String body(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A GET of {@code target}: its path is the raw path of the URI, before any query. */
    private record TargetRequest(String target) implements Request {
        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public URI uri() {
            return URI.create(target);
        }

        @Override
        public String path() {
            String pathAndQuery = target.startsWith("http://") ? target.substring(target.indexOf('/', 7)) : target;
            int query = pathAndQuery.indexOf('?');
            return query < 0 ? pathAndQuery : pathAndQuery.substring(0, query);
        }

        @Override
        public String query() {
            return uri().getRawQuery();
        }

        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public Headers headers() {
            return Headers.builder().build();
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
