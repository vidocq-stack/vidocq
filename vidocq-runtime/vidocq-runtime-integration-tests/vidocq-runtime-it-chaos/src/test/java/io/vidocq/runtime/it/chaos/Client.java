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
package io.vidocq.runtime.it.chaos;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/**
 * One request on one connection, over a plain socket: a test decides when the answer is read, and when the client
 * goes away. No connection is shared or kept, so that the connections of the server are those the test opened.
 */
final class Client implements AutoCloseable {

    /** A read or a condition that takes longer is a hang, which fails the test: no bound on what is tested. */
    private static final int HANG_GUARD_MILLIS = 60_000;

    private final Socket socket;

    private Client(Socket socket) {
        this.socket = socket;
    }

    record Response(int status, String body) {
    }

    /** A connection that has sent nothing yet. */
    static Client connect(URI application) {
        Socket socket = new Socket();
        try {
            socket.setSoTimeout(HANG_GUARD_MILLIS);
            socket.connect(new InetSocketAddress(application.getHost(), application.getPort()), HANG_GUARD_MILLIS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Client(socket);
    }

    /** Sends a request and returns without waiting for its answer. */
    static Client send(URI application, String method, String path) {
        Client client = connect(application);
        client.write(method, path);
        return client;
    }

    /**
     * One request of each resource, alone. Concurrent first requests of a resource class can get a 500 while Cassini
     * prepares its adapter, which is not what these tests are about.
     */
    static void warmUp(URI application) {
        for (String path : new String[] {"/api/ping", "/api/items/warm-up"}) {
            Response response = get(application, path);
            if (response.status() != 200) {
                throw new AssertionError(path + " answered " + response);
            }
        }
    }

    void write(String method, String path) {
        try {
            socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Response get(URI application, String path) {
        try (Client client = send(application, "GET", path)) {
            return client.response();
        }
    }

    static Response post(URI application, String path) {
        try (Client client = send(application, "POST", path)) {
            return client.response();
        }
    }

    /**
     * The answer, read to the end of the connection. A connection the server ended without answering has the status
     * {@code -1}.
     */
    Response response() {
        String answer;
        try {
            answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (SocketException e) {
            return new Response(-1, e.getMessage());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!answer.startsWith("HTTP/1.1 ")) {
            return new Response(-1, answer);
        }
        return new Response(Integer.parseInt(answer.substring(9, 12)),
                answer.substring(answer.indexOf("\r\n\r\n") + 4));
    }

    /** Goes away as a client that dies does: the connection is reset. */
    void reset() {
        try {
            socket.setSoLinger(true, 0);
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Waits for a condition the server reaches without telling anyone, such as a counter going back to zero. */
    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long giveUp = System.nanoTime() + HANG_GUARD_MILLIS * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > giveUp) {
                throw new AssertionError("Never happened: " + what);
            }
            Thread.sleep(10);
        }
    }
}
