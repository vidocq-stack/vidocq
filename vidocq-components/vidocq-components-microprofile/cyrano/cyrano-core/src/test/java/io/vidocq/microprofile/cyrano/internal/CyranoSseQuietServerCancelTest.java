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

import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * A subscription cancelled while the event-stream server is quiet releases the exchange at once: the upstream was only
 * cancelled when the next buffer arrived, so a server that sends nothing kept the connection for ever.
 */
@Timeout(30)
class CyranoSseQuietServerCancelTest {

    @Path("/sse")
    public interface Events {
        @GET
        @Path("/quiet")
        @Produces(MediaType.SERVER_SENT_EVENTS)
        Publisher<String> quiet();
    }

    @Test
    void cancellingWhileTheServerIsQuietClosesTheConnection() throws Exception {
        CountDownLatch closedByClient = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread serving = Thread.ofVirtual().start(() -> serve(server, closedByClient));
            Events client = RestClientBuilder.newBuilder()
                    .baseUri(URI.create("http://127.0.0.1:" + server.getLocalPort()))
                    .build(Events.class);
            CountDownLatch firstEvent = new CountDownLatch(1);
            AtomicReference<Subscription> subscription = new AtomicReference<>();
            client.quiet().subscribe(new Subscriber<>() {
                @Override public void onSubscribe(Subscription s) {
                    subscription.set(s);
                    s.request(Long.MAX_VALUE);
                }
                @Override public void onNext(String item) { firstEvent.countDown(); }
                @Override public void onError(Throwable t) { firstEvent.countDown(); }
                @Override public void onComplete() { firstEvent.countDown(); }
            });
            assertTrue(firstEvent.await(10, TimeUnit.SECONDS), "the first event arrives");

            // The server now says nothing: the cancel does not wait for another buffer.
            subscription.get().cancel();

            assertTrue(closedByClient.await(10, TimeUnit.SECONDS), "the server sees the connection closed");
            serving.join(5_000);
        }
    }

    private static void serve(ServerSocket server, CountDownLatch closedByClient) {
        try (Socket socket = server.accept()) {
            InputStream in = socket.getInputStream();
            int blank = 0;
            while (blank < 4) {
                int b = in.read();
                if (b < 0) return;
                blank = (b == '\r' || b == '\n') ? blank + 1 : 0;
            }
            OutputStream out = socket.getOutputStream();
            String event = "data: one\n\n";
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + Integer.toHexString(event.length()) + "\r\n" + event + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            // Quiet from here: what comes back, when the client goes away, is the end of the stream or an error.
            try {
                while (in.read() >= 0) {
                    // nothing more is expected from the client
                }
            } catch (IOException _) {
                // reset: the client is gone
            }
            closedByClient.countDown();
        } catch (IOException _) {
            closedByClient.countDown();
        }
    }
}
