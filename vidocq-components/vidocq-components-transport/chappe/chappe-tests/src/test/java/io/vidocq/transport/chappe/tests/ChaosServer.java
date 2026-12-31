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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.testsupport.RawClient;

/**
 * A server with {@value #SLOTS} connection slots, over one of the four transports, for the tests of clients that
 * stall, stop reading or reset. {@link #assertSlotsFree()} shows from outside that every slot came back: as many new
 * connections as there are slots are served at once.
 */
final class ChaosServer implements AutoCloseable {

    /** The protocol and the channel a test runs over. */
    enum Transport {
        H1,
        H1_TLS,
        H2,
        H2_TLS;

        boolean tls() {
            return this == H1_TLS || this == H2_TLS;
        }

        boolean h2() {
            return this == H2 || this == H2_TLS;
        }
    }

    static final int SLOTS = 3;

    /** Only keeps a broken server from hanging the build: no test measures against it. */
    private static final long GUARD_SECONDS = 60;

    private static final int MAX_WINDOW = Integer.MAX_VALUE;

    /** The TLS contexts of both sides, made once: {@code keytool} takes seconds. */
    private static final class Tls {
        static final SSLContext SERVER;
        static final SSLContext CLIENT;

        static {
            try {
                KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
                SERVER = TlsFixtures.context(keys, TlsFixtures.trustStore());
                CLIENT = TlsFixtures.context(null, TlsFixtures.trustStore(TlsFixtures.certificate(keys, "server")));
            } catch (Exception e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /**
     * A response body with no end, read until it is closed; the latch it was given counts down at its close.
     */
    static final class EndlessBody extends InputStream {
        private final CountDownLatch closed;
        private final AtomicBoolean done = new AtomicBoolean();

        EndlessBody(CountDownLatch closed) {
            this.closed = closed;
        }

        @Override
        public int read() throws IOException {
            var one = new byte[1];
            read(one, 0, 1);
            return one[0];
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done.get()) throw new InterruptedIOException("body closed");
            return len; // whatever the array holds
        }

        @Override
        public void close() {
            if (done.compareAndSet(false, true)) closed.countDown();
        }
    }

    private final Transport transport;
    private final Server server;
    private volatile CountDownLatch held = new CountDownLatch(0);
    private volatile CountDownLatch release = new CountDownLatch(0);

    private ChaosServer(Transport transport, Handler handler, UnaryOperator<Server.Builder> settings) {
        this.transport = transport;
        var builder = Server.builder().port(0).maxConnections(SLOTS).handler(request -> {
            if (!request.path().equals("/hold")) return handler.handle(request);
            held.countDown();
            release.await(GUARD_SECONDS, TimeUnit.SECONDS);
            return Response.ok("held");
        });
        if (transport.tls()) builder.tls(Tls.SERVER, ClientAuth.NONE);
        this.server = settings.apply(builder).build();
    }

    static ChaosServer start(Transport transport, Handler handler, UnaryOperator<Server.Builder> settings) {
        var chaos = new ChaosServer(transport, handler, settings);
        chaos.server.start();
        return chaos;
    }

    int port() {
        return server.port();
    }

    RawClient connect() throws IOException {
        return connect(0);
    }

    /** A connection over this transport, the TLS handshake done, nothing of HTTP sent yet. */
    RawClient connect(int receiveBuffer) throws IOException {
        return transport.tls()
                ? RawClient.connectTls(port(), Tls.CLIENT, transport.h2() ? "h2" : "http/1.1", receiveBuffer)
                : RawClient.connect(port(), receiveBuffer);
    }

    /** The HTTP/2 side of a connection: the preface and the SETTINGS exchange. */
    static H2TestConnection h2(RawClient client) throws IOException {
        var h2 = over(client.socket());
        h2.preface();
        h2.frame(TYPE_SETTINGS, 0, 0, new byte[0]);
        h2.flush();
        H2TestConnection.Frame frame;
        do {
            frame = h2.read();
        } while (frame.type() != TYPE_SETTINGS || (frame.flags() & FLAG_ACK) != 0);
        h2.frame(TYPE_SETTINGS, FLAG_ACK, 0, new byte[0]);
        h2.flush();
        return h2;
    }

    /** As {@link #h2}, with windows so large that only TCP holds the server back once this client stops reading. */
    static H2TestConnection h2WithOpenWindows(RawClient client) throws IOException {
        var h2 = h2(client);
        h2.frame(TYPE_SETTINGS, 0, 0, setting(0x4, MAX_WINDOW)); // SETTINGS_INITIAL_WINDOW_SIZE
        h2.frame(
                TYPE_WINDOW_UPDATE,
                0,
                0,
                ByteBuffer.allocate(4).putInt(MAX_WINDOW - 65_535).array());
        h2.flush();
        return h2;
    }

    static void await(CountDownLatch latch, String what) throws InterruptedException {
        assertTrue(latch.await(GUARD_SECONDS, TimeUnit.SECONDS), () -> what + ": " + latch.getCount() + " missing");
    }

    /** Opens {@value #SLOTS} new connections and sees their requests served at once: no slot is still taken. */
    void assertSlotsFree() throws Exception {
        held = new CountDownLatch(SLOTS);
        release = new CountDownLatch(1);
        var clients = new ArrayList<RawClient>();
        var streams = new ArrayList<H2TestConnection>();
        try {
            for (int i = 0; i < SLOTS; i++) {
                var client = connect();
                clients.add(client);
                if (transport.h2()) {
                    var h2 = h2(client);
                    streams.add(h2);
                    h2.headers(1, true, requestHeaders("GET", "/hold"));
                    h2.flush();
                } else {
                    client.send("GET /hold HTTP/1.1\r\nHost: localhost\r\n\r\n");
                }
            }
            await(held, "new connections served at once");
            release.countDown();
            for (var h2 : streams) assertEquals("200", h2.reply(1).status());
            if (!transport.h2()) {
                for (var client : clients) assertTrue(client.readHead().startsWith("HTTP/1.1 200 "));
            }
        } finally {
            release.countDown();
            for (var client : clients) client.close();
        }
    }

    @Override
    public void close() {
        release.countDown();
        server.stop();
    }
}
