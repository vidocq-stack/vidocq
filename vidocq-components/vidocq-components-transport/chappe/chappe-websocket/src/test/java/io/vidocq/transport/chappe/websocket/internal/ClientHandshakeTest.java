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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.UnaryOperator;

import io.vidocq.transport.chappe.api.Headers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The client's half of the opening handshake (RFC 6455 §4.1): what it asks, and which answers it accepts. */
class ClientHandshakeTest {

    private static final URI CHAT = URI.create("ws://example.org:8080/chat?room=1");

    @Test
    void theRequestAsksForTheUpgrade() {
        var handshake = handshake(CHAT, Headers.of("X-Trace", "7"), List.of("v2", "v1"), h -> h);

        var lines = lines(handshake);

        assertEquals("GET /chat?room=1 HTTP/1.1", lines.getFirst());
        assertTrue(
                lines.containsAll(List.of(
                        "Host: example.org:8080",
                        "Upgrade: websocket",
                        "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13",
                        "Sec-WebSocket-Protocol: v2, v1",
                        "X-Trace: 7")),
                lines.toString());
        assertEquals(16, Base64.getDecoder().decode(key(handshake)).length);
        assertTrue(new String(handshake.requestHead(), StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n"));
    }

    @Test
    void eachHandshakeHasItsOwnKey() {
        assertNotEquals(key(handshake(CHAT)), key(handshake(CHAT)));
    }

    @ParameterizedTest
    @CsvSource({
        "ws://h, GET / HTTP/1.1",
        "ws://h?a=b, GET /?a=b HTTP/1.1",
        "ws://h/a%20b, GET /a%20b HTTP/1.1",
        "ws://h/\u00e9t\u00e9, GET /%C3%A9t%C3%A9 HTTP/1.1"
    })
    void theTargetOfTheRequest(String uri, String line) {
        assertEquals(line, lines(handshake(URI.create(uri))).getFirst());
    }

    @Test
    void theHookSeesEveryHeaderAndChangesItsOwn() {
        var seen = new Headers[1];
        var handshake = handshake(CHAT, Headers.of("X-Trace", "7"), List.of("v1"), headers -> {
            seen[0] = headers;
            return Headers.builder()
                    .add("Authorization", "Bearer t")
                    .add("Sec-WebSocket-Protocol", "v9")
                    .build();
        });

        assertEquals("7", seen[0].firstOrNull("X-Trace"));
        assertEquals("example.org:8080", seen[0].firstOrNull("Host"));
        assertEquals(key(handshake), seen[0].firstOrNull("Sec-WebSocket-Key"));
        var sent = lines(handshake);
        assertTrue(sent.contains("Authorization: Bearer t"), sent.toString());
        assertTrue(sent.contains("Sec-WebSocket-Protocol: v9"), sent.toString());
        assertFalse(sent.contains("X-Trace: 7"), sent.toString());
    }

    /** What the handshake rests on, and what would give the request a body, is Chappe's: a hook cannot forge it. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Host",
                "upgrade",
                "Connection",
                "Sec-WebSocket-Key",
                "Sec-WebSocket-Version",
                "Content-Length",
                "Transfer-Encoding"
            })
    void aHeaderOfTheHandshakeIsNotTheHooks(String name) {
        var handshake = handshake(CHAT, Headers.empty(), List.of(), headers -> {
            var all = Headers.builder();
            headers.forEach(h -> all.add(h.name(), h.value()));
            return all.add(name, "forged").build();
        });

        var sent = lines(handshake);

        assertTrue(sent.stream().noneMatch(line -> line.contains("forged")), sent.toString());
        assertEquals(1, sent.stream().filter(line -> line.startsWith("Host: ")).count());
    }

    @Test
    void aLineBreakInAHeaderIsRefusedWithoutBeingQuoted() {
        var none = Headers.empty();
        List<String> noSubprotocol = List.of();
        var forged = new OneHeader("X-A", "secret\r\nHost: b");

        var refused =
                assertThrows(IllegalArgumentException.class, () -> handshake(CHAT, none, noSubprotocol, _ -> forged));

        assertFalse(refused.getMessage().contains("secret"), refused.getMessage());
    }

    @Test
    void theAnswerOfTheServerIsAccepted() throws IOException {
        var handshake = handshake(CHAT, Headers.empty(), List.of("v1", "v2"), h -> h);

        assertNull(handshake.accept(answer(handshake).build(101)));
        assertEquals(
                "v2",
                handshake.accept(
                        answer(handshake).with("Sec-WebSocket-Protocol", "v2").build(101)));
        assertNull(handshake.accept(answer(handshake)
                .without("Upgrade")
                .with("upgrade", "WebSocket")
                .build(101)));
        assertNull(handshake.accept(answer(handshake)
                .without("Connection")
                .with("Connection", "keep-alive, UPGRADE")
                .build(101)));
    }

    /** The subprotocols asked are the ones sent, once the hook is done with them. */
    @Test
    void theSubprotocolOfTheHookIsTheOneAccepted() throws IOException {
        var handshake =
                handshake(CHAT, Headers.empty(), List.of("v1"), _ -> Headers.of("Sec-WebSocket-Protocol", "v8,v9"));

        assertEquals(
                "v9",
                handshake.accept(
                        answer(handshake).with("Sec-WebSocket-Protocol", "v9").build(101)));
        var old = answer(handshake).with("Sec-WebSocket-Protocol", "v1").build(101);
        assertThrows(IOException.class, () -> handshake.accept(old));
    }

    @Test
    void anAnswerThatDoesNotOpenAWebSocketIsRefused() {
        var handshake = handshake(CHAT, Headers.empty(), List.of("v1"), h -> h);

        refused(handshake, answer(handshake).build(200), "200");
        refused(handshake, answer(handshake).without("Upgrade").build(101), "Upgrade");
        refused(
                handshake,
                answer(handshake).without("Upgrade").with("Upgrade", "h2c").build(101),
                "Upgrade");
        refused(handshake, answer(handshake).without("Connection").build(101), "Connection");
        refused(
                handshake,
                answer(handshake)
                        .without("Connection")
                        .with("Connection", "close")
                        .build(101),
                "Connection");
        refused(handshake, answer(handshake).without("Sec-WebSocket-Accept").build(101), "Sec-WebSocket-Accept");
        refused(
                handshake,
                answer(handshake)
                        .without("Sec-WebSocket-Accept")
                        .with("Sec-WebSocket-Accept", "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
                        .build(101),
                "Sec-WebSocket-Accept");
        refused(
                handshake,
                answer(handshake).with("Sec-WebSocket-Protocol", "zz").build(101),
                "subprotocol");
        refused(
                handshake,
                answer(handshake)
                        .with("Sec-WebSocket-Protocol", "v1")
                        .with("Sec-WebSocket-Protocol", "v1")
                        .build(101),
                "subprotocol");
        refused(
                handshake,
                answer(handshake)
                        .with("Sec-WebSocket-Extensions", "permessage-deflate")
                        .build(101),
                "extension");
    }

    private static void refused(ClientHandshake handshake, ResponseHead answer, String why) {
        var refused = assertThrows(IOException.class, () -> handshake.accept(answer));

        assertTrue(refused.getMessage().contains(why), refused.getMessage());
        assertTrue(refused.getMessage().contains("ws://example.org:8080"), refused.getMessage());
        assertFalse(refused.getMessage().contains("room"), refused.getMessage());
    }

    private static ClientHandshake handshake(URI uri) {
        return handshake(uri, Headers.empty(), List.of(), h -> h);
    }

    private static ClientHandshake handshake(
            URI uri, Headers headers, List<String> subprotocols, UnaryOperator<Headers> hook) {
        return ClientHandshake.of(uri, headers, subprotocols, hook);
    }

    private static List<String> lines(ClientHandshake handshake) {
        return List.of(new String(handshake.requestHead(), StandardCharsets.ISO_8859_1).split("\r\n"));
    }

    private static String key(ClientHandshake handshake) {
        return handshake.headers().firstOrNull("Sec-WebSocket-Key");
    }

    private static Answer answer(ClientHandshake handshake) {
        return new Answer(Headers.builder()
                .add("Upgrade", "websocket")
                .add("Connection", "Upgrade")
                .add("Sec-WebSocket-Accept", WebSocketHandshake.computeAccept(key(handshake)))
                .build());
    }

    /** An answer a test takes a header from, or adds one to. */
    private record Answer(Headers headers) {

        Answer with(String name, String value) {
            var all = Headers.builder();
            headers.forEach(h -> all.add(h.name(), h.value()));
            return new Answer(all.add(name, value).build());
        }

        Answer without(String name) {
            var all = Headers.builder();
            headers.forEach(h -> {
                if (!h.name().equals(name)) all.add(h.name(), h.value());
            });
            return new Answer(all.build());
        }

        ResponseHead build(int status) {
            return new ResponseHead(status, headers);
        }
    }

    /** Headers an application implements itself, which checks nothing. */
    private record OneHeader(String name, String value) implements Headers {

        @Override
        public java.util.Optional<String> first(String asked) {
            return asked.equalsIgnoreCase(name) ? java.util.Optional.of(value) : java.util.Optional.empty();
        }

        @Override
        public List<String> all(String asked) {
            return first(asked).stream().toList();
        }

        @Override
        public boolean contains(String asked) {
            return first(asked).isPresent();
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public java.util.Iterator<Entry> iterator() {
            return List.of(new Entry(name, value)).iterator();
        }
    }
}
