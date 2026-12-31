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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The prefix of a mount (BUG-20261205-15), and the path the access log writes below one (BUG-20261205-11). */
class RouterMountTest {

    /** What a mounted handler sees of the request. */
    private static final Handler SEEN =
            request -> Response.ok(request.contextPath() + "|" + request.path() + "|" + request.pathInfo());

    private final HttpClient client =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private Server server;

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    @ParameterizedTest
    @CsvSource({
        "/,     /,          |/|/",
        "/,     /a/b,       |/a/b|/a/b",
        "'',    /a/b,       |/a/b|/a/b",
        "/api/, /api,       /api|/|/",
        "/api/, /api/,      /api|/|/",
        "/api/, /api/items, /api|/items|/items",
        "/api,  /api/items, /api|/items|/items"
    })
    void aPrefixMatchesWithOrWithoutItsTrailingSlash(String prefix, String path, String seen) throws Exception {
        start(Router.builder().mount(prefix, SEEN).build());

        HttpResponse<String> response = get(path);

        assertEquals(200, response.statusCode());
        assertEquals(seen, response.body());
    }

    @Test
    void aTrailingSlashDoesNotWidenThePrefix() throws Exception {
        start(Router.builder().mount("/api/", SEEN).build());

        assertEquals(404, get("/apis").statusCode());
    }

    @Test
    void aGroupMountsOnItsOwnRoot() throws Exception {
        start(Router.builder().group("/v1", v1 -> v1.mount("/", SEEN)).build());

        assertEquals("/v1|/items|/items", get("/v1/items").body());
    }

    @Test
    void aMountOnTheRootKeepsTheFullPathWithoutStripping() throws Exception {
        start(Router.builder().mount("/", SEEN, false).build());

        assertEquals("|/a/b|/a/b", get("/a/b").body());
    }

    @Test
    void theAccessLogWritesThePathTheClientAskedForBelowAMount() throws Exception {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Filter log = Filter.accessLog(lines::add);
        start(Router.builder()
                .filter(log)
                .get("/route/{id}", SEEN)
                .mount("/api", SEEN)
                .mount("/full", SEEN, false)
                .mount(
                        "/outer",
                        Router.builder().filter(log).mount("/inner", SEEN).build())
                .build());

        for (String path : List.of("/api/hello", "/api", "/api/folder/", "/full/hello", "/route/1")) {
            get(path);
            assertEquals(path, loggedPath(lines.removeFirst()));
        }
        get("/outer/inner/hello");
        assertEquals(
                List.of("/outer/inner/hello", "/outer/inner/hello"),
                lines.stream().map(RouterMountTest::loggedPath).toList());
    }

    /** The target of the request line in quotes: {@code "GET /api/hello HTTP/1.1"}. */
    private static String loggedPath(String line) {
        String requestLine = line.substring(line.indexOf('"') + 1, line.lastIndexOf('"'));
        return requestLine.substring(requestLine.indexOf(' ') + 1, requestLine.lastIndexOf(' '));
    }

    private void start(Router router) {
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + server.port() + path))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
