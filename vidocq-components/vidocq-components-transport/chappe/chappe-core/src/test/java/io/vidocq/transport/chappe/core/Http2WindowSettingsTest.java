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
package io.vidocq.transport.chappe.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The HTTP/2 receive windows of the builder: Jetty's defaults, the values it refuses at the call, and the pair it
 * refuses once built.
 */
class Http2WindowSettingsTest {

    @Test
    void theBuilderDefaultsToOneMebibyteAndHalfAMebibyte() {
        Server server = new ChappeServerBuilder().handler(_ -> Response.ok()).build();

        assertEquals(1_048_576, server.config().http2ConnectionWindow());
        assertEquals(524_288, server.config().http2StreamWindow());
    }

    @Test
    void theBuilderKeepsWhatItWasGiven() {
        Server server = new ChappeServerBuilder()
                .http2ConnectionWindow(3_000_000)
                .http2StreamWindow(65_535)
                .handler(_ -> Response.ok())
                .build();

        assertEquals(3_000_000, server.config().http2ConnectionWindow());
        assertEquals(65_535, server.config().http2StreamWindow());
    }

    @Test
    void theBuilderDefaultsToAFewHundredOpenFilesAndKeepsWhatItWasGiven() {
        assertEquals(
                256,
                new ChappeServerBuilder()
                        .handler(_ -> Response.ok())
                        .build()
                        .config()
                        .maxOpenFiles());
        assertEquals(
                -1,
                new ChappeServerBuilder()
                        .maxOpenFiles(-1)
                        .handler(_ -> Response.ok())
                        .build()
                        .config()
                        .maxOpenFiles());
        assertEquals(
                8,
                new ChappeServerBuilder()
                        .maxOpenFiles(8)
                        .handler(_ -> Response.ok())
                        .build()
                        .config()
                        .maxOpenFiles());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2})
    void theBuilderRefusesAMostOpenFilesThatIsNotAMaximum(int max) {
        var builder = new ChappeServerBuilder();

        var e = assertThrows(IllegalArgumentException.class, () -> builder.maxOpenFiles(max));
        assertEquals("maxOpenFiles must be positive, or -1 for no limit, got " + max, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {65_534, 0, -1})
    void theBuilderRefusesAConnectionWindowUnderTheHttp2DefaultAtOnce(int bytes) {
        var builder = new ChappeServerBuilder();

        var e = assertThrows(IllegalArgumentException.class, () -> builder.http2ConnectionWindow(bytes));
        assertEquals(
                "http2ConnectionWindow must be between 65535 and 2147483647 bytes (RFC 9113 section 6.9.1), got "
                        + bytes,
                e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {65_534, 0, -1})
    void theBuilderRefusesAStreamWindowUnderTheHttp2DefaultAtOnce(int bytes) {
        var builder = new ChappeServerBuilder();

        var e = assertThrows(IllegalArgumentException.class, () -> builder.http2StreamWindow(bytes));
        assertEquals(
                "http2StreamWindow must be between 65535 and 2147483647 bytes (RFC 9113 section 6.9.1), got " + bytes,
                e.getMessage());
    }

    @Test
    void aStreamWindowWiderThanTheConnectionWindowIsRefusedWhenTheServerIsBuilt() {
        var builder = new ChappeServerBuilder()
                .http2ConnectionWindow(200_000)
                .http2StreamWindow(300_000)
                .handler(_ -> Response.ok());

        var e = assertThrows(IllegalArgumentException.class, builder::build);
        assertEquals(
                "http2StreamWindow (300000) must not exceed http2ConnectionWindow (200000): a stream cannot hold more"
                        + " than its connection, so the wider window would never be used",
                e.getMessage());
    }

    @Test
    void theOrderOfTheCallsDoesNotMatter() {
        Server widerFirst = new ChappeServerBuilder()
                .http2ConnectionWindow(4_000_000)
                .http2StreamWindow(2_000_000)
                .handler(_ -> Response.ok())
                .build();
        Server narrowerFirst = new ChappeServerBuilder()
                .http2StreamWindow(2_000_000)
                .http2ConnectionWindow(4_000_000)
                .handler(_ -> Response.ok())
                .build();

        assertEquals(widerFirst.config(), narrowerFirst.config());
    }
}
