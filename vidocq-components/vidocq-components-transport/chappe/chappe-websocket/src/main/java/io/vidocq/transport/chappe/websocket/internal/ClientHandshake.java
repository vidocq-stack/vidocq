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
package io.vidocq.transport.chappe.websocket.internal;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.websocket.WebSocketRefusedException;

/**
 * The client's half of the opening handshake (RFC 6455 §4.1): the request it sends, and the answer it accepts.
 *
 * @param origin where it connects
 * @param target the target of the request: the path and the query of the URI
 * @param headers every header of the request, in the order it is sent
 */
record ClientHandshake(ClientOrigin origin, String target, Headers headers) {

    private static final String UPGRADE = "Upgrade";
    private static final String SUBPROTOCOL = "Sec-WebSocket-Protocol";
    private static final String KEY = "Sec-WebSocket-Key";

    /**
     * The headers the handshake rests on, which Chappe writes, and the ones that would announce a body: the bytes after
     * the request would then be read as one.
     */
    static final Set<String> RESERVED = Set.of(
            "host",
            "upgrade",
            "connection",
            "sec-websocket-key",
            "sec-websocket-version",
            "content-length",
            "transfer-encoding");

    /** What the key of a handshake is drawn from (RFC 6455 §4.1: selected randomly for each connection). */
    private static final SecureRandom KEYS = new SecureRandom();

    private static final int KEY_BYTES = 16;

    /**
     * The handshake of a connection to {@code uri}.
     *
     * @param extra the application's own headers; the {@linkplain #RESERVED reserved ones} are left out
     * @param subprotocols the subprotocols asked for, the preferred one first
     * @param hook sees every header of the request, and returns the ones to send; what it says of the reserved ones is
     *     ignored
     * @throws IllegalArgumentException if a client cannot connect to {@code uri}, or a header is not valid
     */
    static ClientHandshake of(URI uri, Headers extra, List<String> subprotocols, UnaryOperator<Headers> hook) {
        var origin = ClientOrigin.of(uri);
        var key = new byte[KEY_BYTES];
        KEYS.nextBytes(key);
        var own = List.of(
                new Headers.Entry("Host", origin.hostHeader()),
                new Headers.Entry(UPGRADE, "websocket"),
                new Headers.Entry("Connection", UPGRADE),
                new Headers.Entry(KEY, Base64.getEncoder().encodeToString(key)),
                new Headers.Entry("Sec-WebSocket-Version", "13"));

        var proposed = Headers.builder();
        own.forEach(header -> proposed.add(header.name(), header.value()));
        if (!subprotocols.isEmpty()) proposed.add(SUBPROTOCOL, String.join(", ", subprotocols));
        extra.forEach(header -> proposed.add(header.name(), header.value()));

        var chosen = Objects.requireNonNull(hook.apply(proposed.build()), "the headers of the request");
        var sent = Headers.builder();
        own.forEach(header -> sent.add(header.name(), header.value()));
        HeaderFields.validatedUpgradeHeaders(chosen, RESERVED)
                .forEach(header -> sent.add(header.name(), header.value()));
        return new ClientHandshake(origin, target(uri), sent.build());
    }

    private static String target(URI uri) {
        // Other than ASCII, a java.net.URI may hold letters it does not escape by itself.
        var ascii = URI.create(uri.toASCIIString());
        String path = ascii.getRawPath() == null || ascii.getRawPath().isEmpty() ? "/" : ascii.getRawPath();
        return ascii.getRawQuery() == null ? path : path + "?" + ascii.getRawQuery();
    }

    /** The bytes of the request. */
    byte[] requestHead() {
        var head = new StringBuilder(256).append("GET ").append(target).append(" HTTP/1.1\r\n");
        for (var header : headers) {
            head.append(header.name()).append(": ").append(header.value()).append("\r\n");
        }
        // Field values are one byte per char (HeaderFields.isFieldValue), and the target is ASCII.
        return head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Checks that {@code answer} opens the connection (RFC 6455 §4.1).
     *
     * @return the subprotocol the server chose, {@code null} if none
     * @throws IOException if it does not; the message names the origin and what is wrong, not what the server wrote
     */
    String accept(ResponseHead answer) throws IOException {
        if (answer.status() != 101) {
            throw new WebSocketRefusedException(origin.toString(), answer.status());
        }
        var upgrade = answer.headers().all(UPGRADE);
        if (upgrade.size() != 1 || !upgrade.getFirst().equalsIgnoreCase("websocket")) {
            throw refused("its Upgrade header is not websocket");
        }
        if (tokens(answer.headers(), "Connection").stream().noneMatch("upgrade"::equalsIgnoreCase)) {
            throw refused("its Connection header does not hold Upgrade");
        }
        String expected = WebSocketHandshake.computeAccept(headers.firstOrNull(KEY));
        if (!answer.headers().all("Sec-WebSocket-Accept").equals(List.of(expected))) {
            throw refused("its Sec-WebSocket-Accept header does not answer the key of this handshake");
        }
        if (!tokens(answer.headers(), "Sec-WebSocket-Extensions").isEmpty()) {
            throw refused("it accepts an extension, and Chappe has none");
        }
        return acceptedSubprotocol(answer);
    }

    private String acceptedSubprotocol(ResponseHead answer) throws IOException {
        var chosen = answer.headers().all(SUBPROTOCOL);
        if (chosen.isEmpty()) return null;
        if (chosen.size() > 1 || !tokens(headers, SUBPROTOCOL).contains(chosen.getFirst())) {
            throw refused("it chose a subprotocol this client did not ask for");
        }
        return chosen.getFirst();
    }

    /** The elements of a header whose value is a list, over all its lines. */
    private static List<String> tokens(Headers headers, String name) {
        return headers.all(name).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .filter(token -> !token.isEmpty())
                .toList();
    }

    private IOException refused(String why) {
        return new IOException("The answer of the server at " + origin + " does not open a WebSocket: " + why);
    }
}
