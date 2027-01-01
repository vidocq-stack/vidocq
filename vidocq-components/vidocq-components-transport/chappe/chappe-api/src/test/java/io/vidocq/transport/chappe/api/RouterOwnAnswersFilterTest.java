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

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * The filters of the root builder also run around the answers of the router itself to a path no route or mount matches
 * (the 404, the {@code notFound} handler's) and to a method a route does not have (the 405): a filter that logs, adds
 * a header or guards does not miss them (BUG-20270101-113). The 400 to a path that does not resolve stays before every
 * filter (BUG-20261219-43).
 */
class RouterOwnAnswersFilterTest {

    private static final Handler OK = _ -> Response.ok("ok");

    private final List<String> seen = new ArrayList<>();

    /** Records the path and the status of each request it sees, and adds a header. */
    private final Filter recording = next -> request -> {
        Response response = next.handle(request);
        seen.add(request.path() + " " + response.status().code());
        return response;
    };

    @Test
    void theAnswerForAPathNoRouteMatchesPassesThroughTheRootFilters() throws Exception {
        var router = Router.builder().get("/a", OK).filter(recording).build();

        assertEquals(404, status(router, HttpMethod.GET, "/missing"));
        assertEquals(List.of("/missing 404"), seen);
    }

    @Test
    void theNotFoundHandlerRunsBehindTheRootFilters() throws Exception {
        var router = Router.builder()
                .get("/a", OK)
                .notFound(_ -> Response.of(StatusCode.GONE))
                .filter(recording)
                .build();

        assertEquals(410, status(router, HttpMethod.GET, "/missing"));
        assertEquals(List.of("/missing 410"), seen);
    }

    @Test
    void theAnswerForAMethodARouteDoesNotHavePassesThroughTheRootFilters() throws Exception {
        var router = Router.builder().get("/a", OK).filter(recording).build();

        assertEquals(405, status(router, HttpMethod.POST, "/a"));
        assertEquals(List.of("/a 405"), seen);
    }

    @Test
    void aRootGuardAnswersBeforeTheNotFoundHandler() throws Exception {
        var called = new boolean[1];
        var router = Router.builder()
                .get("/a", OK)
                .notFound(_ -> {
                    called[0] = true;
                    return Response.of(StatusCode.NOT_FOUND);
                })
                .filter(_ -> _ -> Response.of(StatusCode.UNAUTHORIZED))
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/missing"));
        assertEquals(false, called[0]);
    }

    @Test
    void thePathThatDoesNotResolveIsStillRefusedBeforeEveryFilter() throws Exception {
        var router = Router.builder().get("/a", OK).filter(recording).build();

        assertEquals(400, status(router, HttpMethod.GET, "/../x"));
        assertEquals(List.of(), seen);
    }

    private static int status(Router router, HttpMethod method, String path) throws Exception {
        return router.handle(new PathRequest(method, path)).status().code();
    }

    private record PathRequest(HttpMethod method, String path) implements Request {
        @Override
        public URI uri() {
            return URI.create("http://localhost" + path);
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
