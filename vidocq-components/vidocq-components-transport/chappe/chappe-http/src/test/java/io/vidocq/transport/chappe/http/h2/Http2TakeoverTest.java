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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.TYPE_DATA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.ConnectionUpgrade;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.takeover.Http1Handover;
import io.vidocq.transport.chappe.http.takeover.Http1Takeover;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;

/**
 * The HTTP/2 transport runs a protocol through {@link Http2Takeover} alone, never by the type of a protocol: the route
 * answers a {@link Takeover} that is one, and the protocol writes the response of the stream. A connection takeover
 * has no place on an HTTP/2 stream (RFC 9113 section 8.6): 505, a WebSocket upgrade as a generic one. A takeover no
 * protocol runs: 500.
 */
class Http2TakeoverTest {

    /** A protocol of one stream: it writes a head, then "taken over" as the whole body. */
    private record StreamProtocol(AtomicBoolean ran) implements Takeover, Http2Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.OK;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }

        @Override
        public boolean streamsRequestBody() {
            return false;
        }

        @Override
        public void takeOver(Http2Stream stream, HttpRequestImpl request, Http2Connection connection)
                throws IOException {
            ran.set(true);
            connection.writeResponseHeaders(stream, 299, Headers.of("x-protocol", "stream"), false);
            byte[] body = "taken over".getBytes(StandardCharsets.US_ASCII);
            connection.sendDataChunked(stream, body, 0, body.length, true);
        }
    }

    /** A connection takeover of a protocol module, as a WebSocket upgrade is. */
    private record ConnectionProtocol() implements Takeover, Http1Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.SWITCHING_PROTOCOLS;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }

        @Override
        public void takeOver(Http1Handover connection) {
            throw new AssertionError("an HTTP/2 stream is never handed over as a connection");
        }
    }

    /** A takeover no protocol of the transport runs. */
    private record Orphan() implements Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.OK;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }
    }

    @Test
    void aStreamTakeoverWritesTheResponseOfItsStream() {
        var ran = new AtomicBoolean();
        List<H2Wire.Frame> frames =
                H2Wire.exchange(_ -> new StreamProtocol(ran), 1, H2Wire.headers(1, true, H2Wire.get()));

        assertTrue(ran.get(), "the protocol should run");
        assertEquals("299", H2Wire.status(frames, 1));
        H2Wire.Frame data = H2Wire.first(frames, TYPE_DATA);
        assertNotNull(data, "frames=" + frames);
        assertEquals("taken over".length(), data.length());
    }

    @Test
    void aGenericUpgradeAnswers505() {
        List<H2Wire.Frame> frames = H2Wire.exchange(
                _ -> new ConnectionUpgrade(StatusCode.SWITCHING_PROTOCOLS, Headers.empty(), _ -> {}),
                1,
                H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("505", H2Wire.status(frames, 1));
    }

    @Test
    void theConnectionTakeoverOfAProtocolAnswers505() {
        List<H2Wire.Frame> frames =
                H2Wire.exchange(_ -> new ConnectionProtocol(), 1, H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("505", H2Wire.status(frames, 1));
    }

    @Test
    void aTakeoverNoProtocolRunsAnswers500() {
        List<H2Wire.Frame> frames = H2Wire.exchange(_ -> new Orphan(), 1, H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("500", H2Wire.status(frames, 1));
    }
}
