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
package io.vidocq.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * {@link Router.Builder#add(Routes)}, the extension point of the protocol modules: the routes it adds are routes of
 * the builder, in a group of their own with no prefix of its own. They get the builder's filters, those added before
 * and after them, the prefix of the group they are added in; a filter they add guards them alone; they cannot set the
 * router's fallback; and the first route registered for a method and a path answers, theirs or not.
 */
class RouterAddRoutesTest {

    private static final Handler OK = _ -> Response.ok("ok");
    private static final Filter DENY = _ -> _ -> Response.of(StatusCode.UNAUTHORIZED);

    /** Routes as a protocol module gives them: a route of a method it picks, behind a filter of its own. */
    private static Routes protocol(String pattern, Filter own) {
        return router -> router.filter(own).route(HttpMethod.POST, pattern, OK);
    }

    @Test
    void theAddedRoutesAreRouted() throws Exception {
        var router =
                Router.builder().add(r -> r.get("/a", OK).post("/b/{id}", OK)).build();

        assertEquals(200, status(router, HttpMethod.GET, "/a"));
        assertEquals(200, status(router, HttpMethod.POST, "/b/1"));
        assertEquals(405, status(router, HttpMethod.GET, "/b/1"));
    }

    @Test
    void theBuildersFiltersGuardTheAddedRoutesWhateverTheOrder() throws Exception {
        var before = Router.builder().filter(DENY).add(r -> r.get("/a", OK)).build();
        var after = Router.builder().add(r -> r.get("/a", OK)).filter(DENY).build();

        assertEquals(401, status(before, HttpMethod.GET, "/a"));
        assertEquals(401, status(after, HttpMethod.GET, "/a"));
    }

    @Test
    void aFilterTheRoutesAddGuardsThemAlone() throws Exception {
        var router =
                Router.builder().get("/open", OK).add(protocol("/rpc", DENY)).build();

        assertEquals(401, status(router, HttpMethod.POST, "/rpc"));
        assertEquals(200, status(router, HttpMethod.GET, "/open"), "the filter of the added routes stays theirs");
    }

    @Test
    void theRoutesAddedInAGroupGetItsPrefix() throws Exception {
        var router = Router.builder()
                .group("/api", api -> api.add(r -> r.get("/a", OK)))
                .build();

        assertEquals(200, status(router, HttpMethod.GET, "/api/a"));
        assertEquals(404, status(router, HttpMethod.GET, "/a"));
    }

    @Test
    void theAddedRoutesCannotSetTheFallback() {
        var builder = Router.builder();

        assertThrows(IllegalStateException.class, () -> builder.add(r -> r.notFound(OK)));
    }

    @Test
    void theFirstRouteOfAMethodAndAPathAnswers() throws Exception {
        Handler first = _ -> Response.ok("first");
        var router = Router.builder().get("/x", first).add(r -> r.get("/x", OK)).build();

        assertEquals(
                "first",
                new String(
                        router.handle(new PathRequest(HttpMethod.GET, "/x"))
                                .body()
                                .asInputStream()
                                .readAllBytes(),
                        StandardCharsets.UTF_8));
    }

    private static int status(Router router, HttpMethod method, String path) throws Exception {
        return router.handle(new PathRequest(method, path)).status().code();
    }

    /** A request of a path, with no header, no query and no body. */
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
