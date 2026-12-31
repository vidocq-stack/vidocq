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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.gen.ComponentInstance;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When the endpoint Foy created for {@code connectToServer} is destroyed, on a transport the tests play. */
@Timeout(60)
class ClientConnectionEndTest {

    private static final URI SOMEWHERE = URI.create("ws://example.org/");
    private static final ClientEndpointConfig PLAIN = ClientEndpointConfig.Builder.create().build();

    /** Hears nothing. */
    public static final class Silent extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            // nothing to do
        }
    }

    private final AtomicInteger destroyed = new AtomicInteger();
    private final ExecutorService transport = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stop() {
        transport.shutdownNow();
    }

    /** Gives {@code endpoint}, and counts its destructions. */
    private FoyWebSocketContainer container(Endpoint endpoint, WebSocketConnector connector) {
        return new FoyWebSocketContainer(new ComponentInstantiator() {
            @Override
            public <T> T newInstance(Class<T> type) {
                return type.cast(endpoint);
            }

            @Override
            public <T> ComponentInstance<T> createInstance(Class<T> type) {
                return new ComponentInstance<>(newInstance(type), destroyed::incrementAndGet);
            }
        }, SessionLimits.DEFAULTS, connector);
    }

    @Test
    void aConnectionThatFailsDestroysTheEndpoint() {
        var container = container(new Silent(), (_, _) -> {
            throw new IOException("refused");
        });

        assertThrows(IOException.class, () -> container.connectToServer(Silent.class, PLAIN, SOMEWHERE));

        assertEquals(1, destroyed.get());
    }

    @Test
    void aConnectionThatEndsBeforeItsSessionDestroysTheEndpoint() {
        var container = container(new Silent(), (_, connection) -> connection.ended());

        var failure = assertThrows(IOException.class,
                () -> container.connectToServer(Silent.class, PLAIN, SOMEWHERE));

        assertTrue(failure.getMessage().contains("ended before it opened"), failure::getMessage);
        assertEquals(1, destroyed.get());
    }

    /** Nobody gets the session then, which still lives in its {@code onOpen}. */
    @Test
    void anInterruptedCallClosesTheSessionAndDestroysTheEndpointWithIt() throws Exception {
        var inOnOpen = new CountDownLatch(1);
        var goOn = new CountDownLatch(1);
        var destroyedInOnOpen = new CompletableFuture<Integer>();
        var peer = new FakePeer();
        var opened = new CompletableFuture<WebSocketListener>();
        var endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                inOnOpen.countDown();
                try {
                    goOn.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                destroyedInOnOpen.complete(destroyed.get());
            }
        };
        var container = container(endpoint, (_, connection) -> {
            var _ = transport.submit(() -> {
                WebSocketListener listener = connection.opened("");
                opened.complete(listener);
                listener.onOpen(peer);
                return null;
            });
        });
        var thrown = new CompletableFuture<Exception>();
        var interrupted = new CompletableFuture<Boolean>();
        Thread caller = Thread.ofVirtual().start(() -> {
            thrown.complete(assertThrows(IOException.class,
                    () -> container.connectToServer(endpoint.getClass(), PLAIN, SOMEWHERE)));
            interrupted.complete(Thread.currentThread().isInterrupted());
        });
        inOnOpen.await();

        caller.interrupt();

        assertInstanceOf(InterruptedIOException.class, thrown.get());
        assertTrue(interrupted.get());
        goOn.countDown();
        assertEquals(0, destroyedInOnOpen.get());
        assertTrue(peer.closed.await(30, TimeUnit.SECONDS));
        assertEquals(1001, peer.closeCode());
        opened.get().onClose(1001, "");
        assertEquals(1, destroyed.get());
    }
}
