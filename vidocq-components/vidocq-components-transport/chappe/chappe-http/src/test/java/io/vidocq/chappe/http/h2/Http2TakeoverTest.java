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
package io.vidocq.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import io.vidocq.chappe.api.ConnectionUpgrade;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.api.Takeover;
import io.vidocq.chappe.api.WebSocketHandler;
import io.vidocq.chappe.api.WebSocketUpgrade;

import org.junit.jupiter.api.Test;

/**
 * What the HTTP/2 transport does with a {@link Takeover} it cannot run on a stream. A connection takeover has no place
 * on an HTTP/2 stream (RFC 9113 section 8.6): {@code 505}, a WebSocket upgrade as a generic one. A takeover no protocol
 * of the transport runs gets {@code 500}, never a plain response. (The gRPC calls it does run are covered by the gRPC
 * transport tests.)
 */
class Http2TakeoverTest {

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
    void aGenericUpgradeAnswers505() {
        List<H2Wire.Frame> frames = H2Wire.exchange(
                _ -> new ConnectionUpgrade(StatusCode.SWITCHING_PROTOCOLS, Headers.empty(), _ -> {}),
                1,
                H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("505", H2Wire.status(frames, 1));
    }

    @Test
    void aWebSocketUpgradeAnswers505() {
        List<H2Wire.Frame> frames = H2Wire.exchange(
                _ -> new WebSocketUpgrade(new WebSocketHandler() {}), 1, H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("505", H2Wire.status(frames, 1));
    }

    @Test
    void aTakeoverNoProtocolRunsAnswers500() {
        List<H2Wire.Frame> frames = H2Wire.exchange(_ -> new Orphan(), 1, H2Wire.headers(1, true, H2Wire.get()));

        assertEquals("500", H2Wire.status(frames, 1));
    }
}
