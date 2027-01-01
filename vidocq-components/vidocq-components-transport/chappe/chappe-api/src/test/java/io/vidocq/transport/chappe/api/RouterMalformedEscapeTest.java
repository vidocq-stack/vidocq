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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/**
 * The router matches a pattern on the path as it came, its literal segments compared with the path's as plain strings
 * (RFC 3986 §6.2.1), and decodes the captured segments afterwards (RFC 3986 §2.4), only once the whole pattern matched
 * and the route is chosen. A malformed escape in a captured segment stopped the route loop with a 400 before the
 * later literal segments were compared, so a later route, a mount or the 404 never saw the request.
 */
class RouterMalformedEscapeTest {

    private final AtomicInteger editCalls = new AtomicInteger();

    private Router router() {
        return Router.builder()
                .get("/{a}/edit/{b}", _ -> {
                    editCalls.incrementAndGet();
                    return Response.ok("edit");
                })
                .get(
                        "/legacy%zz/view/{b}",
                        req -> Response.ok("view:" + req.pathParams().get("b")))
                .post("/{a}/save", _ -> Response.ok("save"))
                .post("/{x}/sync", _ -> Response.ok("post-sync"))
                .get(
                        "/{y}/sync",
                        req -> Response.ok("get-sync:" + req.pathParams().get("y")))
                .mount("/files%zz", req -> Response.ok("mount:" + req.path()))
                .notFound(_ -> Response.builder()
                        .status(StatusCode.NOT_FOUND)
                        .body("none")
                        .build())
                .build();
    }

    @Test
    void aLaterRouteWithTheSameLiteralEscapeIsReached() throws Exception {
        var response = router().handle(get("/legacy%zz/view/7%20x"));
        assertEquals(200, response.status().code());
        assertEquals("view:7 x", body(response));
        assertEquals(0, editCalls.get());
    }

    @Test
    void aMountIsReached() throws Exception {
        var response = router().handle(get("/files%zz/view/1"));
        assertEquals(200, response.status().code());
        assertEquals("mount:/view/1", body(response));
    }

    @Test
    void theNotFoundHandlerIsReached() throws Exception {
        var response = router().handle(get("/%zz/view"));
        assertEquals(404, response.status().code());
        assertEquals("none", body(response));
    }

    @Test
    void aRouteThatMatchesItsCaptureWithAMalformedEscapeIsStill400() throws Exception {
        var response = router().handle(get("/%zz/edit/1"));
        assertEquals(400, response.status().code());
        assertEquals(0, editCalls.get(), "the handler does not run");
    }

    @Test
    void aMalformedEscapeInALaterCaptureIsStill400() throws Exception {
        var response = router().handle(get("/a/edit/%4"));
        assertEquals(400, response.status().code());
        assertEquals(0, editCalls.get(), "the handler does not run");
    }

    @Test
    void aHeadOnAMalformedCaptureIs400() throws Exception {
        var response = router().handle(new MethodRequest(HttpMethod.HEAD, "/%zz/edit/1"));
        assertEquals(400, response.status().code());
        assertEquals(0, editCalls.get(), "the handler does not run");
    }

    @Test
    void aLaterRouteOfTheRightMethodDecodesItsCapture() throws Exception {
        var router = router();
        assertEquals(400, router.handle(get("/%zz/sync")).status().code());
        assertEquals("get-sync:a b", body(router.handle(get("/a%20b/sync"))));
        assertEquals("post-sync", body(router.handle(new MethodRequest(HttpMethod.POST, "/a%20b/sync"))));
    }

    @Test
    void aPathThatMatchesForAnotherMethodIs405() throws Exception {
        var response = router().handle(get("/%zz/save"));
        assertEquals(405, response.status().code());
        assertEquals("POST", response.headers().firstOrNull("Allow"));
    }

    /**
     * A {@code %} that starts no escape, followed by escapes of hex digits: the routing key would read {@code %2e},
     * and the capture decoded from it {@code ..}. Refused with 400 before any filter or handler.
     */
    @Test
    void aPathWhoseRoutingKeyWouldHoldANewEscapeIs400() throws Exception {
        var filtered = new AtomicInteger();
        var router = Router.builder()
                .filter(next -> request -> {
                    filtered.incrementAndGet();
                    return next.handle(request);
                })
                .get("/files/{name}/{rest}", req -> Response.ok(req.pathParams().toString()))
                .build();
        assertEquals(400, router.handle(get("/files/%%32e%%32e/x")).status().code());
        assertEquals(400, router.handle(get("/files/%%32%66/x")).status().code());
        assertEquals(0, filtered.get(), "no filter runs");
    }

    @Test
    void wellFormedCapturesAreDecoded() throws Exception {
        var response = Router.builder()
                .get("/users/{id}/{rest}", req -> Response.ok(req.pathParams().toString()))
                .build()
                .handle(get("/users/John%20Doe/a%2Fb"));
        assertEquals("{id=John Doe, rest=a/b}", body(response));
    }

    private static String body(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Request get(String path) {
        return new MethodRequest(HttpMethod.GET, path);
    }

    /** A request of a raw path, with no header and no query. */
    private record MethodRequest(HttpMethod method, String path) implements Request {
        @Override
        public URI uri() {
            return URI.create("http://localhost");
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
