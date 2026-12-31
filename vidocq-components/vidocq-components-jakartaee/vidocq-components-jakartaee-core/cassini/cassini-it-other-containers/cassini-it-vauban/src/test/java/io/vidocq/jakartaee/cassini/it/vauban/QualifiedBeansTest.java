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
package io.vidocq.jakartaee.cassini.it.vauban;

import io.vidocq.jakartaee.cassini.cdi.CassiniScopeExtension;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.transport.chappe.api.Server;
import jakarta.ws.rs.core.Application;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A resource and a provider whose beans have only a qualifier other than {@code @Default} are served as the beans
 * they are: injected, in their scope, destroyed as any other. A lookup by class asks for {@code @Default}, found
 * none, and Cassini built them with their no-arg constructor (CASSINI-064).
 */
class QualifiedBeansTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private VaubanContainer container;
    private Server server;
    private String base;

    @BeforeEach
    void start() {
        Lifecycles.reset();
        container = VaubanContainer.builder()
                .addBeanClass(CassiniScopeExtension.class)
                .addBeanClass(Formats.class)
                .addBeanClass(TaggedResource.class)
                .addBeanClass(TaggedRequestResource.class)
                .addBeanClass(TaggedFilter.class)
                .build();
        var stack = CassiniStack.builder().application(new Application() {}).build();
        // Port 0: the server keeps the free port the system gives it (CASSINI-048).
        server = Server.builder().host("127.0.0.1").port(0).handler(new ChappeHttpAdapter(stack.adapter())).build();
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
        container.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), path + ": " + response.body());
        return response;
    }

    @Test
    void aDependentResourceIsInjectedAndLivesForItsRequest() throws Exception {
        assertEquals("tagged:42", get("/tagged").body());
        assertEquals("tagged:42", get("/tagged").body());
        assertAll(
                () -> assertEquals(2, Lifecycles.createdCount(TaggedResource.class), "one per request"),
                () -> assertEquals(2, Lifecycles.destroyedCount(TaggedResource.class), "destroyed with its request"));
    }

    @Test
    void aRequestScopedResourceIsTheInstanceOfItsRequest() throws Exception {
        assertEquals("tagged-request:42", get("/tagged-request").body());
        assertEquals("tagged-request:42", get("/tagged-request").body());
        assertAll(
                () -> assertEquals(2, Lifecycles.createdCount(TaggedRequestResource.class), "one per request"),
                () -> assertEquals(2, Lifecycles.destroyedCount(TaggedRequestResource.class),
                        "destroyed with its request context"));
    }

    @Test
    void aProviderIsInjected() throws Exception {
        assertEquals("42", get("/tagged").headers().firstValue(TaggedFilter.HEADER).orElse(null));
    }
}
