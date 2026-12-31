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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Two routes of the same method and the same pattern are refused by {@link Router.Builder#build()}: the second one
 * could never answer, and the silence hid configuration mistakes (and made gRPC and gRPC-Web on one path impossible
 * to notice as a conflict).
 * <p>
 * A duplicate is two registrations whose method is the same and whose pattern, with the prefix of the groups applied
 * and the trailing slash dropped, matches exactly the same paths: the same text, or the same text with the name of a
 * {@code {param}} changed. Overlap is not a duplicate ({@code /users/me} and {@code /users/{id}}, a wildcard and a
 * literal): the first route that matches answers, as before.
 */
class RouterDuplicateRouteTest {

    private static final Handler OK = _ -> Response.ok("ok");

    private static IllegalStateException refused(Router.Builder builder) {
        return assertThrows(IllegalStateException.class, builder::build);
    }

    @Test
    void theSameMethodAndPatternIsRefused() {
        var builder = Router.builder().get("/users", OK).get("/users", OK);

        var e = refused(builder);

        assertTrue(e.getMessage().contains("GET /users"), e.getMessage());
    }

    @Test
    void theRefusalComesAtBuildNotAtRegistration() {
        var builder = Router.builder().get("/users", OK);

        builder.get("/users", OK); // registering does not throw: build() reports every duplicate together

        refused(builder);
    }

    @Test
    void everyDuplicateIsReportedTogether() {
        var builder =
                Router.builder().get("/a", OK).get("/a", OK).post("/b/{id}", OK).post("/b/{other}", OK);

        var message = refused(builder).getMessage();

        assertTrue(message.contains("GET /a"), message);
        assertTrue(message.contains("POST /b/{id}"), message);
        assertTrue(message.contains("POST /b/{other}"), message);
    }

    @Test
    void theSamePatternOfAnotherMethodIsAccepted() throws Exception {
        var router = Router.builder()
                .get("/users", OK)
                .post("/users", OK)
                .put("/users/{id}", OK)
                .delete("/users/{id}", OK)
                .build();

        assertEquals(200, status(router, HttpMethod.GET, "/users"));
        assertEquals(200, status(router, HttpMethod.POST, "/users"));
        assertEquals(200, status(router, HttpMethod.DELETE, "/users/1"));
    }

    @Test
    void theSameMethodOfAnotherPatternIsAccepted() {
        assertNotNull(Router.builder()
                .get("/users", OK)
                .get("/accounts", OK)
                .get("/users/{id}", OK)
                .build());
    }

    @Test
    void aHeadRouteAndAGetRouteOfOnePatternAreAccepted() throws Exception {
        Handler head = _ -> Response.of(StatusCode.NO_CONTENT);
        var router = Router.builder().get("/x", OK).head("/x", head).build();

        assertEquals(200, status(router, HttpMethod.GET, "/x"));
        assertEquals(204, status(router, HttpMethod.HEAD, "/x"), "a HEAD route still takes precedence over GET");
    }

    @Test
    void aTrailingSlashIsTheSameRoute() {
        refused(Router.builder().get("/users", OK).get("/users/", OK));
        refused(Router.builder().get("/users/{id}/", OK).get("/users/{id}", OK));
    }

    @Test
    void theRootPatternIsOneRoute() {
        refused(Router.builder().get("/", OK).get("/", OK));
    }

    @Test
    void twoPatternsThatDifferByTheNameOfAParameterOnlyAreTheSameRoute() {
        var builder = Router.builder().get("/users/{id}", OK).get("/users/{userId}", OK);

        var message = refused(builder).getMessage();

        assertTrue(message.contains("/users/{id}"), message);
        assertTrue(message.contains("/users/{userId}"), message);
    }

    @Test
    void aParameterIsNotALiteral() {
        assertNotNull(Router.builder()
                .get("/users/{id}", OK)
                .get("/users/me", OK)
                .get("/users/{id}/orders", OK)
                .get("/users/{id}/{order}", OK)
                .get("/users/{id}/{order}/lines", OK)
                .build());
    }

    @Test
    void overlappingPatternsAreNotDuplicates() throws Exception {
        Handler star = _ -> Response.ok("star");
        var router = Router.builder()
                .get("/files/*", star)
                .get("/files/readme", OK)
                .get("/files", OK)
                .get("/*", star)
                .build();

        assertEquals(200, status(router, HttpMethod.GET, "/files/readme"));
        assertEquals(200, status(router, HttpMethod.GET, "/files"));
        assertEquals(200, status(router, HttpMethod.GET, "/other/deep"));
    }

    @Test
    void aWildcardIsComparedAsWritten() {
        refused(Router.builder().get("/files/*", OK).get("/files/*", OK));
        assertNotNull(
                Router.builder().get("/files/*", OK).get("/documents/*", OK).build());
    }

    @Test
    void aGroupPrefixThatMakesTwoRegistrationsIdenticalIsRefused() {
        var builder = Router.builder().get("/api/users", OK).group("/api", api -> api.get("/users", OK));

        var message = refused(builder).getMessage();

        assertTrue(message.contains("GET /api/users"), message);
        assertTrue(message.contains("group \"/api\""), message);
        assertTrue(message.contains("root"), message);
    }

    @Test
    void twoGroupsOfTheSamePrefixCollideLikeTheRoutesTheyHold() {
        refused(Router.builder()
                .group("/api", api -> api.get("/users", OK))
                .group("/api", api -> api.get("/users", OK)));
    }

    @Test
    void theSamePatternInTwoGroupsOfOtherPrefixesIsAccepted() {
        assertNotNull(Router.builder()
                .group("/v1", api -> api.get("/users", OK))
                .group("/v2", api -> api.get("/users", OK))
                .build());
    }

    @Test
    void aGroupedRouteIsNotTheRootRouteOfTheSameLocalPattern() {
        assertNotNull(Router.builder()
                .get("/users", OK)
                .group("/api", api -> api.get("/users", OK))
                .build());
    }

    @Test
    void aSetOfRoutesAddedCollidingWithADirectRouteIsRefused() {
        Routes contributed = router -> router.post("/rpc", OK);
        var builder = Router.builder().post("/rpc", OK).add(contributed);

        var message = refused(builder).getMessage();

        assertTrue(message.contains("POST /rpc"), message);
    }

    @Test
    void twoSetsOfRoutesAddedCollidingWithEachOtherAreRefused() {
        Routes first = router -> router.get("/ws", OK);
        Routes second = router -> router.get("/ws", OK);

        refused(Router.builder().add(first).add(second));
    }

    @Test
    void aSetOfRoutesAddedInAGroupCollidesThroughThePrefix() {
        Routes contributed = router -> router.get("/users", OK);

        refused(Router.builder().get("/api/users", OK).group("/api", api -> api.add(contributed)));
    }

    @Test
    void oneRegistrationServingTwoProtocolsIsAccepted() throws Exception {
        // What GrpcRoutes#grpcAndGrpcWeb does: one POST route, the content-type choosing inside the route.
        Routes grpcAndGrpcWeb = router -> router.post("/echo.Echo/Say", OK);
        var router = Router.builder().add(grpcAndGrpcWeb).build();

        assertEquals(200, status(router, HttpMethod.POST, "/echo.Echo/Say"));
    }

    @Test
    void mountsAreAsBefore() throws Exception {
        Handler mounted = _ -> Response.ok("mounted");
        var router = Router.builder()
                .get("/api/x", OK)
                .mount("/api", mounted)
                .mount("/api", mounted)
                .mount("/", mounted)
                .build();

        assertEquals(200, status(router, HttpMethod.GET, "/api/x"));
        assertEquals(200, status(router, HttpMethod.GET, "/api/y"), "a mount answers what no route matches");
    }

    @Test
    void aRouterWithoutDuplicateStillAnswers() throws Exception {
        var router = Router.builder()
                .get("/a", OK)
                .group("/g", g -> g.get("/a", OK).post("/a", OK))
                .build();

        assertEquals(200, status(router, HttpMethod.GET, "/g/a"));
        assertEquals(404, status(router, HttpMethod.GET, "/nothing"));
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
