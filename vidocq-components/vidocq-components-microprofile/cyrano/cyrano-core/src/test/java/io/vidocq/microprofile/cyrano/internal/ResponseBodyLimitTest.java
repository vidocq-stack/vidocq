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
package io.vidocq.microprofile.cyrano.internal;

import com.sun.net.httpserver.HttpServer;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The body of a response is read into memory up to a maximum size, whether the server declares its length or
 * streams it without end.
 */
@Timeout(30)
class ResponseBodyLimitTest {

    private static final int LIMIT = 1000;

    @Path("/")
    public interface BodyApi {
        @GET
        @Path("declared")
        String declared();

        @GET
        @Path("chunked")
        String chunked();

        @GET
        @Path("endless")
        String endless();

        @GET
        @Path("exact")
        String exact();

        @GET
        @Path("endless")
        CompletionStage<String> endlessAsync();

        @GET
        @Path("exact")
        CompletionStage<String> exactAsync();
    }

    private HttpServer server;
    private URI baseUri;
    private final List<BodyApi> clients = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/declared", ex -> {
            byte[] payload = "d".repeat(LIMIT + 1).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(payload);
            } catch (IOException _) {
                //the client refused the body
            }
        });
        server.createContext("/chunked", ex -> {
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                os.write("c".repeat(LIMIT + 1).getBytes(StandardCharsets.UTF_8));
            } catch (IOException _) {
                //the client refused the body
            }
        });
        server.createContext("/endless", ex -> {
            ex.sendResponseHeaders(200, 0);
            byte[] piece = "e".repeat(8192).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = ex.getResponseBody()) {
                //Bounded here only so that a broken client cannot hang the build.
                for (int i = 0; i < 4096; i++) {
                    os.write(piece);
                    os.flush();
                }
            } catch (IOException _) {
                //the client cancelled the exchange
            }
        });
        server.createContext("/exact", ex -> {
            byte[] payload = "ü".repeat(LIMIT / 2).getBytes(StandardCharsets.UTF_8); // 2 bytes each
            ex.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            ex.sendResponseHeaders(200, payload.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        baseUri = URI.create("http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                + server.getAddress().getPort());
    }

    @AfterEach
    void stop() throws Exception {
        for (BodyApi client : clients) {
            ((AutoCloseable) client).close(); // ends the HttpClient of the client
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private BodyApi client() {
        BodyApi client = new CyranoRestClientBuilder()
                .baseUri(baseUri)
                .property(CyranoHttpTransport.MAX_RESPONSE_BODY_BYTES_PROPERTY, LIMIT)
                .build(BodyApi.class);
        clients.add(client);
        return client;
    }

    private static void assertTooLarge(Throwable failure) {
        assertTrue(String.valueOf(failure.getMessage()).contains(Integer.toString(LIMIT)),
                () -> "the failure names the maximum: " + failure);
    }

    @Test
    void a_declared_length_over_the_maximum_fails() {
        BodyApi api = client();
        assertTooLarge(assertThrows(ProcessingException.class, api::declared));
    }

    @Test
    void a_streamed_body_over_the_maximum_fails() {
        BodyApi api = client();
        assertTooLarge(assertThrows(ProcessingException.class, api::chunked));
    }

    @Test
    void an_endless_body_is_cut_at_the_maximum() {
        BodyApi api = client();
        assertTooLarge(assertThrows(ProcessingException.class, api::endless));
    }

    @Test
    void a_body_of_exactly_the_maximum_is_read_with_its_charset() {
        assertEquals("ü".repeat(LIMIT / 2), client().exact());
    }

    @Test
    void the_asynchronous_path_is_bounded_too() {
        var pending = client().endlessAsync().toCompletableFuture();
        var failure = assertThrows(ExecutionException.class, () -> pending.get(20, TimeUnit.SECONDS));
        assertTooLarge(failure.getCause());
    }

    @Test
    void the_asynchronous_path_reads_a_body_within_the_maximum() throws Exception {
        assertEquals("ü".repeat(LIMIT / 2), client().exactAsync().toCompletableFuture().get(20, TimeUnit.SECONDS));
    }

    @Test
    void the_default_maxima_apply_without_the_properties() {
        try (var transport = new CyranoHttpTransport(new CyranoClientConfiguration())) {
            assertEquals(CyranoHttpTransport.DEFAULT_MAX_RESPONSE_BODY_BYTES, transport.maxResponseBodyBytes());
            assertEquals(io.vidocq.microprofile.cyrano.internal.sse.SseEventParser.DEFAULT_MAX_EVENT_CHARS,
                    transport.maxSseEventChars());
        }
    }

    @Test
    void the_maxima_may_be_given_as_text() {
        var configuration = new CyranoClientConfiguration();
        configuration.putProperty(CyranoHttpTransport.MAX_RESPONSE_BODY_BYTES_PROPERTY, "2048");
        configuration.putProperty(CyranoHttpTransport.MAX_SSE_EVENT_CHARS_PROPERTY, " 512 ");
        try (var transport = new CyranoHttpTransport(configuration)) {
            assertEquals(2048L, transport.maxResponseBodyBytes());
            assertEquals(512, transport.maxSseEventChars());
        }
    }

    @Test
    void a_maximum_that_is_not_a_positive_number_is_refused() {
        var negative = new CyranoClientConfiguration();
        negative.putProperty(CyranoHttpTransport.MAX_RESPONSE_BODY_BYTES_PROPERTY, "-1");
        assertThrows(IllegalArgumentException.class, () -> new CyranoHttpTransport(negative));
        var text = new CyranoClientConfiguration();
        text.putProperty(CyranoHttpTransport.MAX_SSE_EVENT_CHARS_PROPERTY, "lots");
        assertThrows(IllegalArgumentException.class, () -> new CyranoHttpTransport(text));
    }
}
