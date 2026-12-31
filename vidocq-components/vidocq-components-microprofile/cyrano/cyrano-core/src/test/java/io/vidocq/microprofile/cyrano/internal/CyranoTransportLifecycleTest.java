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
import io.vidocq.microprofile.cyrano.internal.gen.ClientProxyRegistry;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What ends a call and a client (BUG-20261205-58): a body that stalls ends with the read timeout, and closing the
 * client ends its {@link HttpClient}. {@link ReadTimeoutTest} measures the timeout itself.
 */
class CyranoTransportLifecycleTest {

    /** Longer than any run: only a call or a client that never ends waits that long. */
    private static final Duration NEVER = Duration.ofSeconds(30);

    @Path("/")
    public interface Api extends Closeable {
        @GET
        @Path("stalled")
        String stalled();

        @GET
        @Path("stalled")
        CompletionStage<String> stalledLater();

        @GET
        @Path("stalled")
        CompletableFuture<String> stalledFuture();

        @Path("sub")
        SubApi sub();
    }

    public interface SubApi extends Closeable {
        @GET
        @Path("plain")
        String plain();
    }

    private final CountDownLatch bodyStarted = new CountDownLatch(1);
    private final CountDownLatch endOfBody = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private URI baseUri;

    @BeforeEach
    void start() throws IOException {
        TestRuntimeDelegate.install();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        // The headers and the first bytes at once, the rest when the test says so.
        server.createContext("/stalled", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write("first ".getBytes(StandardCharsets.UTF_8));
                out.flush();
                bodyStarted.countDown();
                endOfBody.await(NEVER.toSeconds(), TimeUnit.SECONDS);
                out.write("last".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/sub/plain", exchange -> {
            byte[] body = "plain".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        endOfBody.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    private Api impatientClient() {
        return RestClientBuilder.newBuilder().baseUri(baseUri).readTimeout(200, TimeUnit.MILLISECONDS).build(Api.class);
    }

    private Api clientOn(HttpClient http) {
        var resolved = ClientProxyRegistry.resolve(Api.class);
        var handler = new CyranoInvocationHandler(baseUri, resolved.specs(), new CyranoHttpTransport(http));
        return (Api) resolved.instantiator().apply(handler);
    }

    @Test
    void theReadTimeoutEndsACallWhoseBodyStalls() {
        Api client = impatientClient();

        var failure = assertThrows(ProcessingException.class, client::stalled);

        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
    }

    @Test
    void theReadTimeoutEndsAnAsynchronousCallWhoseBodyStalls() {
        var call = impatientClient().stalledLater().toCompletableFuture();

        var failure = assertThrows(CompletionException.class, call::join);

        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
    }

    /** An exchange left running would keep its connection, and the closed HttpClient with it. */
    @Test
    void aCallThatTimedOutIsCancelled() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        var transport = new CyranoHttpTransport(http, Duration.ofMillis(200), WatchedExchange.JVM_TIMER);
        var request = HttpRequest.newBuilder(baseUri.resolve("/stalled")).build();
        assertThrows(HttpTimeoutException.class, () -> transport.send(request));
        var later = transport.sendAsync(request);
        assertThrows(CompletionException.class, later::join);

        transport.close();

        assertTrue(http.awaitTermination(NEVER), "an exchange is still running");
    }

    @Test
    void aCallInterruptedWhileItWaitsIsCancelled() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        var transport = new CyranoHttpTransport(http, NEVER, WatchedExchange.JVM_TIMER);
        var request = HttpRequest.newBuilder(baseUri.resolve("/stalled")).build();
        var outcome = new CompletableFuture<Throwable>();
        Thread caller = Thread.startVirtualThread(() -> {
            try {
                transport.send(request);
                outcome.complete(null);
            } catch (IOException | InterruptedException failure) {
                outcome.complete(failure);
            }
        });
        assertTrue(bodyStarted.await(NEVER.toSeconds(), TimeUnit.SECONDS));

        caller.interrupt();

        assertInstanceOf(InterruptedException.class, outcome.join());
        transport.close();
        assertTrue(http.awaitTermination(NEVER), "the exchange is still running");
    }

    /** With a read timeout too, the caller receives the I/O failure itself. */
    @Test
    void aRefusedConnectionKeepsItsCause() {
        server.stop(0);
        Api client = impatientClient();

        var failure = assertThrows(ProcessingException.class, client::stalled);
        var later = client.stalledFuture();
        var laterFailure = assertThrows(CompletionException.class, later::join);

        assertInstanceOf(ConnectException.class, failure.getCause());
        assertInstanceOf(ConnectException.class, laterFailure.getCause());
    }

    @Test
    void aBodyThatEndsInTimeIsReadWhole() {
        endOfBody.countDown();
        Api client = RestClientBuilder.newBuilder().baseUri(baseUri)
                .readTimeout(NEVER.toSeconds(), TimeUnit.SECONDS).build(Api.class);

        assertEquals("first last", client.stalled());
        assertEquals("first last", client.stalledFuture().join());
    }

    @Test
    void closingTheClientEndsItsHttpClient() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        Api client = clientOn(http);
        assertEquals("plain", client.sub().plain());

        client.close();

        assertTrue(http.awaitTermination(NEVER), "the HttpClient is still open");
    }

    @Test
    void aCallInProgressEndsNormallyWhenTheClientIsClosed() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        Api client = clientOn(http);
        var call = client.stalledFuture();
        assertTrue(bodyStarted.await(NEVER.toSeconds(), TimeUnit.SECONDS));

        client.close();
        assertFalse(call.isDone());
        endOfBody.countDown();

        assertEquals("first last", call.join());
        assertTrue(http.awaitTermination(NEVER), "the HttpClient is still open");
    }

    @Test
    void closingASubResourceLeavesTheClientOpen() throws IOException {
        Api client = clientOn(HttpClient.newHttpClient());
        SubApi sub = client.sub();
        sub.close();

        assertThrows(IllegalStateException.class, sub::plain);
        assertEquals("plain", client.sub().plain());
        client.close();
    }

    @Test
    void closingTheClientLeavesTheExecutorOfTheApplicationRunning() throws Exception {
        try (ExecutorService mine = Executors.newVirtualThreadPerTaskExecutor()) {
            Api client = RestClientBuilder.newBuilder().baseUri(baseUri).executorService(mine).build(Api.class);
            assertEquals("plain", client.sub().plain());

            client.close();

            assertEquals("still runs", mine.submit(() -> "still runs").get());
        }
    }
}
