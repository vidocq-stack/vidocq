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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.files.StaticFileHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The router picks a route on the path of a request once its {@code .}, {@code ..} and empty segments are resolved:
 * {@code /public/../admin/secret.txt}, {@code //admin/secret.txt} and {@code /./admin/secret.txt} meet the filter of
 * the {@code /admin} group, as a front proxy that resolves them would expect, where they used to miss it and reach the
 * same file through the {@code /} mount. Routes and stripping mounts see that path; a mount that keeps its prefix gets
 * the request as it came. A path that does not resolve within the root, or that spells a dot segment another way, is
 * refused with 400 before any filter runs (BUG-20261219-43).
 */
class NormalizedPathRoutingTest {

    private static final String SECRET = "secret";

    @TempDir
    Path root;

    private Server server;
    private final AtomicInteger handled = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(root.resolve("admin"));
        Files.writeString(root.resolve("admin/secret.txt"), SECRET);
        var site = StaticFileHandler.of(root);
        Filter requireLogin = next -> request -> request.header("Authorization").isPresent()
                ? next.handle(request)
                : Response.of(StatusCode.UNAUTHORIZED);
        Filter count = next -> request -> {
            handled.incrementAndGet();
            return next.handle(request);
        };
        var router = Router.builder()
                .filter(count)
                .group("/admin", admin -> admin.filter(requireLogin).mount("/", site, false))
                // A mount that keeps its prefix, as Foy and Cassini are mounted: it resolves the path itself.
                .group("/container", c -> c.filter(requireLogin)
                        .mount("/", request -> Response.ok(describe("container", request)), false))
                .get("/public/*", request -> Response.ok(describe("public", request)))
                .get("/api/admin/{tenant}/users/{id}", request -> Response.ok(describe("admin-users", request)))
                .get("/api/users/{id}", request -> Response.ok(describe("users", request)))
                .mount("/", site)
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /** The route, {@code path()}, the raw path of {@code uri()} and the captured parameters. */
    private static String describe(String route, Request request) {
        return route + "|" + request.path() + "|" + request.uri().getRawPath() + "|" + request.pathParams();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/admin/secret.txt",
                "//admin/secret.txt",
                "/./admin/secret.txt",
                "/public/../admin/secret.txt",
                "/public/x/../../admin//secret.txt",
                "/admin/./secret.txt",
                "/public/../container/x",
                "//container/x",
                "/admin;x/secret.txt",
                "/;x/admin/secret.txt",
                "/%61dmin/secret.txt",
                "/container;jsessionid=1/x",
                "/%63ontainer/x"
            })
    void everySpellingOfAGuardedPathMeetsTheFilterOfItsGroup(String path) throws IOException {
        assertTrue(http1(path).startsWith("HTTP/1.1 401 "), path);
        assertEquals("401", http2(path).status(), path);
    }

    /**
     * Once the filter admits the request, the {@code /admin} mount, which keeps its prefix, hands the raw path to
     * {@link StaticFileHandler}: it folds the empty and {@code .} segments itself, and refuses a {@code ..} with 403.
     */
    @Test
    void theGuardedFileIsServedOnceTheFilterAdmitsTheRequest() throws IOException {
        for (String path : new String[] {"/admin/secret.txt", "//admin/secret.txt", "/./admin//secret.txt"}) {
            String response = authorized(path);
            assertTrue(response.startsWith("HTTP/1.1 200 "), response);
            assertTrue(response.endsWith("\r\n\r\n" + SECRET), response);
        }
        assertTrue(authorized("/public/../admin/secret.txt").startsWith("HTTP/1.1 403 "));
    }

    private String authorized(String path) throws IOException {
        return exchange("GET " + path + " HTTP/1.1\r\nHost: x\r\nAuthorization: yes\r\nConnection: close\r\n\r\n");
    }

    /**
     * A mount that keeps its prefix is chosen on the normalized path, behind the filters of its group, and gets the
     * request as it came: the Servlet container behind it keeps a raw {@code getRequestURI()} and resolves the path
     * the way its specification says.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/container/a/./b", "/public/../container/x", "//container//x", "/%63ontainer;v=1/x"})
    void aMountThatKeepsItsPrefixGetsTheRequestAsItCame(String path) throws IOException {
        String response = authorized(path + "?q=1");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("\r\n\r\ncontainer|" + path + "|" + path + "|{}"), response);
    }

    /** Routes, wildcards and {@code {param}} captures match the resolved path, and every route reads that one. */
    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {
                "/admin/../public/x; public|/public/x|/public/x|{}",
                "/container/../public/x; public|/public/x|/public/x|{}",
                "//public//x/; public|/public/x/|/public/x/|{}",
                "/api/admin/../users/42; users|/api/users/42|/api/users/42|{id=42}",
                "/api/admin/t/./users/7; admin-users|/api/admin/t/users/7|/api/admin/t/users/7|{tenant=t, id=7}"
            })
    void routesMatchTheResolvedPath(String path, String expected) throws IOException {
        String response = http1(path);
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("\r\n\r\n" + expected), response);
        var reply = http2(path);
        assertEquals("200", reply.status(), path);
        assertEquals(expected, reply.body(), path);
    }

    @Test
    void theUriOfAResolvedPathKeepsItsSchemeAuthorityAndQuery() throws IOException {
        server.stop();
        server = Server.builder()
                .port(0)
                .handler(Router.builder()
                        .get("/public/*", request -> Response.ok(request.uri() + "|" + request.query()))
                        .build())
                .build();
        server.start();
        String response =
                exchange("GET /admin/../public/x?a=/../b HTTP/1.1\r\nHost: h.example\r\nConnection: close\r\n\r\n");
        assertTrue(response.endsWith("\r\n\r\nhttp://h.example/public/x?a=/../b|a=/../b"), response);
        String bare = exchange("GET //public/x HTTP/1.0\r\n\r\n");
        assertTrue(bare.endsWith("\r\n\r\n/public/x|null"), bare);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/..",
                "/../admin/secret.txt",
                "/public/../../admin/secret.txt",
                "/api/admin/%2e%2e/users/42",
                "/public/%2E/x",
                "/public/..;x/admin/secret.txt",
                "/public%2f..%2fadmin/secret.txt",
                "/public\\..\\admin/secret.txt",
                "/container/%2e%2e/admin/secret.txt",
                "/public/%2e%2e/container/x",
                "/container/../../x"
            })
    void whatDoesNotResolveWithinTheRootIsRefusedBeforeAnyFilter(String path) throws IOException {
        assertTrue(http1(path).startsWith("HTTP/1.1 400 "), path);
        assertEquals("400", http2(path).status(), path);
        assertEquals(0, handled.get(), "no filter nor handler may run");
    }

    /** Used as the handler of the server, without a router, {@link StaticFileHandler} resolves the path itself. */
    @Test
    void aStaticFileHandlerWithoutARouterResolvesThePathItself() throws IOException {
        server.stop();
        server = Server.builder().port(0).handler(StaticFileHandler.of(root)).build();
        server.start();
        for (String path : new String[] {"/admin/secret.txt", "//admin/secret.txt", "/./admin//secret.txt"}) {
            String response = http1(path);
            assertTrue(response.startsWith("HTTP/1.1 200 "), response);
            assertTrue(response.endsWith("\r\n\r\n" + SECRET), response);
        }
        assertTrue(http1("/x/../admin/secret.txt").startsWith("HTTP/1.1 403 "));
    }

    private String http1(String path) throws IOException {
        return exchange("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
    }

    private H2TestConnection.Reply http2(String path) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, H2TestConnection.requestHeaders("GET", path));
            h2.flush();
            return h2.reply(1);
        }
    }

    /** Sends {@code request} whole, then reads the response up to the server's close. */
    private String exchange(String request) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
