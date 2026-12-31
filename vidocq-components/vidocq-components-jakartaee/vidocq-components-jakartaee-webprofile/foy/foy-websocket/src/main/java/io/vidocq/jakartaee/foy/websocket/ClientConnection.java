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

import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketRefusedException;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.Extension;
import jakarta.websocket.server.HandshakeRequest;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

/** One call of {@code connectToServer}: the handshake, then the session it opens (WEBSOCKET.md section 10.6). */
final class ClientConnection implements WebSocketConnector.Connection {

    /** The user property that bounds the resolution of the host name and the TCP connection, in milliseconds. */
    static final String CONNECT_TIMEOUT = "io.vidocq.foy.websocket.client.connect-timeout";
    /** The user property that bounds the TLS handshake and the answer of the server together, in milliseconds. */
    static final String HANDSHAKE_TIMEOUT = "io.vidocq.foy.websocket.client.handshake-timeout";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final FoyWebSocketContainer container;
    private final ClientConnectionConfig config;
    private final Endpoint endpoint;
    private final Coders coders;
    private final ConnectionInstances instances;
    private final URI uri;
    /** Fails when the connection ended without a session. */
    private final CompletableFuture<FoySession> session = new CompletableFuture<>();

    /** @param instances what Foy created for the connection, which ends with it */
    ClientConnection(FoyWebSocketContainer container, ClientConnectionConfig config, Endpoint endpoint, Coders coders,
                     ConnectionInstances instances, URI uri) {
        this.container = container;
        this.config = config;
        this.endpoint = endpoint;
        this.coders = coders;
        this.instances = instances;
        this.uri = uri;
    }

    /**
     * Connects, and waits for {@code Endpoint.onOpen} to return.
     *
     * @throws DeploymentException when the URI, a subprotocol or a timeout is wrong, or when the server answers with
     *                             another status than {@code 101}
     * @throws IOException         when the server cannot be reached, or its answer does not open a WebSocket
     */
    FoySession open(WebSocketConnector connector) throws DeploymentException, IOException {
        boolean connected = false;
        try {
            connector.connect(target(), this);
            connected = true;
        } catch (IllegalArgumentException e) {
            throw new DeploymentException("The WebSocket connection is refused: " + e.getMessage(), e);
        } catch (WebSocketRefusedException e) {
            // No endpoint there, or not for this client: the TCK asks for this exception (urimatching).
            throw new DeploymentException(e.getMessage(), e);
        } finally {
            // Once connected, the instances end with the session, or with ended().
            if (!connected) {
                instances.destroy();
            }
        }
        try {
            FoySession opened = session.get();
            opened.awaitOnOpen();
            return opened;
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException _) {
            var _ = session.thenAccept(ClientConnection::giveUp);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while the WebSocket connection opened");
        }
    }

    /** Closes a session nobody will get, on a thread of its own: the caller is interrupted. */
    private static void giveUp(FoySession opened) {
        Thread.ofVirtual().name("foy-websocket-give-up").start(() -> {
            try {
                opened.close(new CloseReason(CloseCodes.GOING_AWAY, ""));
            } catch (IOException _) {
                // the connection is gone already
            }
        });
    }

    // ---------------------------------------------------------------- the transport's events

    @Override
    public WebSocketListener opened(String subprotocol) {
        var opened = new FoySession(container, config,
                new Accepted(subprotocol == null ? "" : subprotocol, endpoint, coders, instances::destroy),
                new OpeningRequest(uri, uri.getRawQuery(), parameters(uri.getRawQuery()), Map.of(), null, null, 0,
                        null));
        session.complete(opened);
        return opened;
    }

    @Override
    public void ended() {
        if (session.completeExceptionally(new IOException("The WebSocket connection ended before it opened"))) {
            instances.destroy();
        } else if (!session.isCompletedExceptionally()) {
            session.join().neverOpened();
        }
    }

    // ---------------------------------------------------------------- the handshake

    private WebSocketConnector.Target target() throws DeploymentException {
        return new WebSocketConnector.Target(uri, config.getPreferredSubprotocols(), config.getSSLContext(),
                timeout(CONNECT_TIMEOUT), timeout(HANDSHAKE_TIMEOUT), this::beforeRequest, this::afterResponse);
    }

    private Map<String, List<String>> beforeRequest(Map<String, List<String>> headers) {
        if (!config.getExtensions().isEmpty()) {
            headers.put(HandshakeRequest.SEC_WEBSOCKET_EXTENSIONS,
                    new ArrayList<>(List.of(config.getExtensions().stream().map(ClientConnection::offer)
                            .collect(Collectors.joining(", ")))));
        }
        if (config.getConfigurator() != null) {
            config.getConfigurator().beforeRequest(headers);
        }
        return headers;
    }

    private void afterResponse(Map<String, List<String>> headers) {
        if (config.getConfigurator() != null) {
            config.getConfigurator().afterResponse(() -> headers);
        }
    }

    /** An extension as the request offers it (RFC 6455 section 9.1). */
    private static String offer(Extension extension) {
        return extension.getName() + extension.getParameters().stream()
                .map(p -> ";" + p.getName() + (p.getValue() == null ? "" : "=" + p.getValue()))
                .collect(Collectors.joining());
    }

    /** A user property in milliseconds, a number or its digits; ten seconds without it. */
    private Duration timeout(String name) throws DeploymentException {
        Object value = config.getUserProperties().get(name);
        if (value == null) {
            return DEFAULT_TIMEOUT;
        }
        try {
            long millis = Long.parseLong(value.toString().strip());
            if (millis > 0) {
                return Duration.ofMillis(millis);
            }
        } catch (NumberFormatException _) {
            // refused below
        }
        throw new DeploymentException("The user property " + name + " must be a positive number of milliseconds");
    }

    /** The parameters of a query string, by name, in its order. */
    static Map<String, List<String>> parameters(String query) {
        var all = new LinkedHashMap<String, List<String>>();
        if (query != null) {
            for (String pair : query.split("&", -1)) {
                if (!pair.isEmpty()) {
                    int equals = pair.indexOf('=');
                    String name = equals < 0 ? pair : pair.substring(0, equals);
                    String value = equals < 0 ? "" : pair.substring(equals + 1);
                    all.computeIfAbsent(decoded(name), _ -> new ArrayList<>()).add(decoded(value));
                }
            }
        }
        all.replaceAll((_, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(all);
    }

    private static String decoded(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
