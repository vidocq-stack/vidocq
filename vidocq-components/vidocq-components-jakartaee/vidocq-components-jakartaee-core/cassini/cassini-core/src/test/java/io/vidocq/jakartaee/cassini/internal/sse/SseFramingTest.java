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
package io.vidocq.jakartaee.cassini.internal.sse;

import io.vidocq.jakartaee.cassini.internal.MessageBodyRegistry;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.sse.OutboundSseEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The SSE format ends a line on CR, LF or CRLF (HTML, "Interpreting an event stream"). Cassini split the data and the
 * comments of an event on LF only, and wrote its id and name as they were: a lone CR in text a client got into an
 * event started a field ({@code id:}, {@code event:}, {@code retry:}) or, followed by an empty line, a whole event in
 * the stream of every subscriber (vidocq-security-scans#128, scan finding {@code 20261203-F5}). Data and comments are
 * now split on the three line ends, each piece on a line of its own, and an id or a name with a line break is
 * refused.
 */
class SseFramingTest {

    private final CassiniSse sse = new CassiniSse();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static String written(OutboundSseEvent event) throws Exception {
        var sink = new CassiniSseEventSink(new MessageBodyRegistry());
        sink.send(event).toCompletableFuture().get();
        return new String(sink.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test
    void aLoneCarriageReturnInTheDataStartsNoField() throws Exception {
        assertEquals("data: hello\ndata: retry: 1\ndata: event: admin\n\n",
                written(sse.newEventBuilder().data("hello\rretry: 1\revent: admin").build()));
    }

    @Test
    void twoCarriageReturnsStartNoEvent() throws Exception {
        assertEquals("data: a\ndata: \ndata: data: forged\n\n",
                written(sse.newEventBuilder().data("a\r\rdata: forged").build()));
    }

    @Test
    void crlfEndsOneLine() throws Exception {
        assertEquals("data: a\ndata: b\n\n", written(sse.newEventBuilder().data("a\r\nb").build()));
    }

    @Test
    void aCommentIsSplitOnEveryLineEndToo() throws Exception {
        assertEquals(": a\n: id: 66\n: b\n\n",
                written(sse.newEventBuilder().comment("a\rid: 66\r\nb").build()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1\nevent: admin", "1\rretry: 0", "1\r\n"})
    void anIdWithALineBreakIsRefused(String id) {
        var sink = new CassiniSseEventSink(new MessageBodyRegistry());
        OutboundSseEvent event = sse.newEventBuilder().id(id).data("x").build();
        assertThrows(IllegalArgumentException.class, () -> sink.send(event));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tick\ndata: forged", "tick\r"})
    void aNameWithALineBreakIsRefused(String name) {
        var sink = new CassiniSseEventSink(new MessageBodyRegistry());
        OutboundSseEvent event = sse.newEventBuilder().name(name).data("x").build();
        assertThrows(IllegalArgumentException.class, () -> sink.send(event));
    }

    @Test
    void anIdAndANameWithoutLineBreakAreWritten() throws Exception {
        assertEquals("id: 42\nevent: tick\ndata: x\n\n",
                written(sse.newEventBuilder().id("42").name("tick").data("x").build()));
    }
}
