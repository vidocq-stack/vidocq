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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * A filter guards every route and mount of the builder it is added to, and of the groups inside it, whatever the
 * order of the calls: a filter added to a group after the group's routes was dropped, so the routes ran without it
 * (BUG-20261219-44). The filters nest by scope, the outer builder's first, then in the order they were added.
 */
class RouterFilterScopeTest {

    private static final Handler OK = _ -> Response.ok("ok");

    /** Answers 401 without calling the handler, as an authentication filter does. */
    private static final Filter DENY = _ -> _ -> Response.of(StatusCode.UNAUTHORIZED);

    @Test
    void aGroupFilterAddedAfterTheGroupsRoutesGuardsThem() throws Exception {
        var router = Router.builder()
                .group(
                        "/admin",
                        a -> a.get("/users", OK).delete("/users/{id}", OK).filter(DENY))
                .get("/open", OK)
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/admin/users"));
        assertEquals(401, status(router, HttpMethod.DELETE, "/admin/users/42"));
        assertEquals(200, status(router, HttpMethod.GET, "/open"), "the group's filter stays in the group");
    }

    @Test
    void aGroupFilterAddedAfterAMountOfTheGroupGuardsIt() throws Exception {
        var router = Router.builder()
                .group("/admin", a -> a.mount("/panel", OK).filter(DENY))
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/admin/panel/x"));
    }

    @Test
    void aFilterAddedAfterANestedGroupGuardsItsRoutes() throws Exception {
        var router = Router.builder()
                .group("/a", a -> a.group("/b", b -> b.get("/x", OK)).filter(DENY))
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/a/b/x"));
    }

    @Test
    void aFilterAddedLastInANestedGroupGuardsItsRoutes() throws Exception {
        var router = Router.builder()
                .group("/a", a -> a.group("/b", b -> b.get("/x", OK).filter(DENY))
                        .get("/y", OK))
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/a/b/x"));
        assertEquals(200, status(router, HttpMethod.GET, "/a/y"), "the inner group's filter stays in it");
    }

    @Test
    void aRootFilterAddedAfterTheRoutesGuardsRoutesGroupsAndMounts() throws Exception {
        var router = Router.builder()
                .get("/r", OK)
                .group("/g", g -> g.get("/x", OK))
                .mount("/m", OK)
                .filter(DENY)
                .build();

        assertEquals(401, status(router, HttpMethod.GET, "/r"));
        assertEquals(401, status(router, HttpMethod.GET, "/g/x"));
        assertEquals(401, status(router, HttpMethod.GET, "/m/x"));
    }

    @Test
    void filtersNestByScopeThenByTheOrderTheyWereAdded() throws Exception {
        var trace = new ArrayList<String>();
        var router = Router.builder()
                .filter(tag("A", trace))
                .get("/r", OK)
                .group("/g", g -> g.get("/x", OK).filter(tag("G", trace)).mount("/m", OK))
                .filter(tag("B", trace))
                .get("/s", OK)
                .build();

        assertEquals(List.of("A", "B"), traceOf(router, "/r", trace));
        assertEquals(List.of("A", "B"), traceOf(router, "/s", trace));
        assertEquals(List.of("A", "B", "G"), traceOf(router, "/g/x", trace));
        assertEquals(List.of("A", "B", "G"), traceOf(router, "/g/m/y", trace));
    }

    @Test
    void theBuilderOfAGroupRefusesAnyCallOnceTheGroupHasReturned() {
        var leaked = new AtomicReference<Router.Builder>();
        Router.builder().group("/g", leaked::set);
        var group = leaked.get();

        assertThrows(IllegalStateException.class, () -> group.filter(DENY));
        assertThrows(IllegalStateException.class, () -> group.get("/x", OK));
        assertThrows(IllegalStateException.class, () -> group.mount("/m", OK));
        assertThrows(IllegalStateException.class, () -> group.group("/h", _ -> {}));
        assertThrows(IllegalStateException.class, () -> group.notFound(OK));
    }

    @Test
    void theBuilderOfAGroupRefusesANotFoundHandler() {
        var refused = new AtomicReference<Throwable>();
        Router.builder().group("/g", g -> refused.set(assertThrows(IllegalStateException.class, () -> g.notFound(OK))));

        assertEquals(IllegalStateException.class, refused.get().getClass());
    }

    @Test
    void aNullFilterIsRefusedAtOnce() {
        var builder = Router.builder();

        assertThrows(NullPointerException.class, () -> builder.filter(null));
    }

    @Test
    void aFilterAddedAfterBuildLeavesTheBuiltRouterAsItIs() throws Exception {
        var builder = Router.builder().get("/r", OK).group("/g", g -> g.get("/x", OK));
        var router = builder.build();
        builder.filter(DENY);

        assertEquals(200, status(router, HttpMethod.GET, "/r"));
        assertEquals(200, status(router, HttpMethod.GET, "/g/x"));
    }

    @Test
    void aFilterAddedSeveralTimesRunsOnceAtItsOutermostPlace() throws Exception {
        var trace = new ArrayList<String>();
        var shared = tag("X", trace);
        var router = Router.builder()
                .filter(shared)
                .group("/g", g -> g.filter(tag("A", trace)).filter(shared).get("/x", OK))
                .get("/r", OK)
                .filter(shared)
                .build();

        assertEquals(List.of("X", "A"), traceOf(router, "/g/x", trace));
        assertEquals(List.of("X"), traceOf(router, "/r", trace));
    }

    private static Filter tag(String name, List<String> trace) {
        return next -> request -> {
            trace.add(name);
            return next.handle(request);
        };
    }

    private static List<String> traceOf(Router router, String path, List<String> trace) throws Exception {
        trace.clear();
        assertEquals(200, status(router, HttpMethod.GET, path));
        return List.copyOf(trace);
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
