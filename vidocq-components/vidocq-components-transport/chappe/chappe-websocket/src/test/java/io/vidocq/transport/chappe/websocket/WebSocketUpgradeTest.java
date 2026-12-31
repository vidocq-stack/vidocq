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
package io.vidocq.transport.chappe.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.takeover.Http1Handover;
import io.vidocq.transport.chappe.http.takeover.Http1Takeover;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;

import org.junit.jupiter.api.Test;

/**
 * The extra headers a {@link WebSocketUpgrade} puts on the {@code 101}, and the transport it runs on: an HTTP/1.1
 * connection, never an HTTP/2 stream, where the transport answers {@code 505} for it as for any connection takeover
 * ({@code Http2TakeoverTest}).
 */
class WebSocketUpgradeTest {

    private static final WebSocketHandler HANDLER = new WebSocketHandler() {};

    @Test
    void anUpgradeTakesAConnectionOverNeverAStream() {
        // Seen as any response, as the transport sees it: the sealed type alone would not compile the second check.
        Object upgrade = WebSocketUpgrade.of(HANDLER);

        assertInstanceOf(Http1Takeover.class, upgrade);
        assertFalse(upgrade instanceof Http2Takeover, "an HTTP/2 stream answers 505 for a WebSocket upgrade");
    }

    @Test
    void extraHeadersAreKept() {
        var headers = Headers.builder()
                .add("Set-Cookie", "JSESSIONID=x")
                .add("X-Trace", "1")
                .build();

        var upgrade = WebSocketUpgrade.of(HANDLER, null, null, headers);

        assertEquals(List.of("Set-Cookie: JSESSIONID=x", "X-Trace: 1"), lines(upgrade.headers()));
    }

    @Test
    void headersChappeWritesAreDropped() {
        var headers = Headers.builder()
                .add("Upgrade", "h2c")
                .add("Connection", "close")
                .add("Server", "x")
                .add("X-Chappe-Build", "x")
                .add("Sec-WebSocket-Accept", "x")
                .add("Sec-WebSocket-Protocol", "x")
                .add("Sec-WebSocket-Extensions", "x")
                .add("Content-Length", "9")
                .add("Transfer-Encoding", "chunked")
                .add("X-Kept", "yes")
                .build();

        var upgrade = WebSocketUpgrade.of(HANDLER, null, null, headers);

        assertEquals(List.of("X-Kept: yes"), lines(upgrade.headers()));
    }

    @Test
    void anUpgradeBuiltWithoutHeadersHasNone() {
        assertEquals(List.of(), lines(WebSocketUpgrade.of(HANDLER, "chat").headers()));
    }

    @Test
    void aValueWithCrLfIsRefused() {
        var headers = Headers.of("X-Evil", "a\r\nInjected: 1");

        assertThrows(IllegalArgumentException.class, () -> WebSocketUpgrade.of(HANDLER, null, null, headers));
    }

    @Test
    void aBadNameIsEscapedInTheMessage() {
        var headers = Headers.of("X-Evil\r\nInjected", "v");

        var e = assertThrows(IllegalArgumentException.class, () -> WebSocketUpgrade.of(HANDLER, null, null, headers));

        assertFalse(e.getMessage().contains("\r") || e.getMessage().contains("\n"), "raw CR or LF in the message");
        assertTrue(e.getMessage().contains("X-Evil\\u000D\\u000AInjected"), e.getMessage());
    }

    @Test
    void theHandlerHearsAHandshakeThatWasNotWritten() {
        var reset = new IOException("reset");
        var heard = new ArrayList<Object>();
        var handler = new WebSocketHandler() {
            @Override
            public void onOpen(WebSocket ws, Request handshake) {
                heard.add("open");
            }

            @Override
            public void onHandshakeFailed(Throwable cause) {
                heard.add(cause);
                throw new IllegalStateException("handler");
            }
        };
        var upgrade = (Http1Takeover) WebSocketUpgrade.of(handler);
        var connection = brokenConnection(reset);

        assertSame(reset, assertThrows(IOException.class, () -> upgrade.takeOver(connection)));
        assertEquals(List.of(reset), heard);
    }

    /** The connection of a valid handshake, whose writes all fail with {@code failure}. */
    private static Http1Handover brokenConnection(IOException failure) {
        var request =
                proxy(Request.class, Map.of("headers", Headers.of("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")));
        var channel = new WritableByteChannel() {
            @Override
            public int write(ByteBuffer src) throws IOException {
                throw failure;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        return proxy(
                Http1Handover.class,
                Map.of("request", request, "config", ServerConfig.DEFAULT, "writeChannel", channel));
    }

    private static <T> T proxy(Class<T> type, Map<String, Object> answers) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, (_, method, _) -> answers.get(method.getName())));
    }

    private static List<String> lines(Headers headers) {
        var lines = new ArrayList<String>();
        for (var entry : headers) {
            lines.add(entry.name() + ": " + entry.value());
        }
        return lines;
    }
}
