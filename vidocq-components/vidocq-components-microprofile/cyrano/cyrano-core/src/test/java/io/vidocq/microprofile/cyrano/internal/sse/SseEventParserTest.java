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
package io.vidocq.microprofile.cyrano.internal.sse;

import jakarta.ws.rs.ProcessingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link SseEventParser} — incremental parser of the
 * {@code text/event-stream} protocol (WHATWG HTML "Server-sent events",
 * §9.2.6 "Interpreting an event stream"), used by the MP Rest Client 4.0
 * SSE support (spec §10, Publisher return types).
 */
class SseEventParserTest {

    @Test
    void dataOnlyEvent_is_dispatched_on_blank_line() {
        var parser = new SseEventParser();
        List<SseEventParser.SseEventData> events = parser.feed("data: hello\n\n");
        assertEquals(1, events.size());
        var ev = events.get(0);
        assertEquals("hello", ev.data());
        assertNull(ev.name());
        assertNull(ev.comment());
        assertNull(ev.id());
        assertNull(ev.retryMillis());
    }

    @Test
    void namedEvent_captures_event_field() {
        var parser = new SseEventParser();
        var events = parser.feed("event: weather\ndata: sunny\n\n");
        assertEquals(1, events.size());
        assertEquals("weather", events.get(0).name());
        assertEquals("sunny", events.get(0).data());
    }

    @Test
    void idField_is_captured_and_persists_to_following_events() {
        var parser = new SseEventParser();
        var events = parser.feed("id: 42\ndata: a\n\ndata: b\n\n");
        assertEquals(2, events.size());
        assertEquals("42", events.get(0).id());
        //WHATWG: the "last event ID" persists across events until overwritten.
        assertEquals("42", events.get(1).id());
    }

    @Test
    void retryField_with_digits_is_parsed_and_nonNumeric_is_ignored() {
        var parser = new SseEventParser();
        var events = parser.feed("retry: 5000\ndata: x\n\nretry: abc\ndata: y\n\n");
        assertEquals(2, events.size());
        assertEquals(5000L, events.get(0).retryMillis());
        assertNull(events.get(1).retryMillis());
    }

    @Test
    void commentOnlyEvent_is_dispatched_with_comment_and_no_data() {
        var parser = new SseEventParser();
        var events = parser.feed(": heartbeat\n\n");
        assertEquals(1, events.size());
        assertEquals("heartbeat", events.get(0).comment());
        assertNull(events.get(0).data());
    }

    @Test
    void multipleCommentLines_are_joined_with_newline() {
        var parser = new SseEventParser();
        var events = parser.feed(": one\n: two\n\n");
        assertEquals(1, events.size());
        assertEquals("one\ntwo", events.get(0).comment());
    }

    /**
     * Data value of a single event, WHATWG field parsing: data lines joined with a newline, a line
     * without colon is a field name with an empty value, only one leading space is stripped, no
     * space keeps the value intact, empty data lines accumulate as newlines.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("singleEventData")
    void single_event_data_follows_the_whatwg_field_parsing(String description, String stream, String expectedData) {
        var parser = new SseEventParser();
        var events = parser.feed(stream);
        assertEquals(1, events.size(), description);
        assertEquals(expectedData, events.get(0).data(), description);
    }

    static Stream<Arguments> singleEventData() {
        return Stream.of(
                Arguments.of("multi-line data is joined with newline", "data: line1\ndata: line2\n\n", "line1\nline2"),
                Arguments.of("field without colon has an empty value", "data\n\n", ""),
                Arguments.of("only one leading space is stripped", "data:  spaced\n\n", " spaced"),
                Arguments.of("no space after colon keeps the value", "data:tight\n\n", "tight"),
                Arguments.of("empty data lines accumulate as newlines", "data:\ndata:\n\n", "\n"));
    }

    @Test
    void emptyStream_produces_no_event() {
        var parser = new SseEventParser();
        assertTrue(parser.feed("").isEmpty());
    }

    @Test
    void event_without_trailing_blank_line_at_eof_is_not_dispatched() {
        var parser = new SseEventParser();
        //WHATWG: "Once the end of file is reached, any pending data must be
        //discarded. (If the file ends in the middle of an event, before the
        //final empty line, the incomplete event is not dispatched.)"
        var events = parser.feed("data: incomplete\n");
        assertTrue(events.isEmpty());
    }

    @Test
    void crlf_cr_and_lf_line_endings_are_all_accepted() {
        var parser = new SseEventParser();
        var events = parser.feed("data: a\r\n\r\ndata: b\r\rdata: c\n\n");
        assertEquals(3, events.size());
        assertEquals("a", events.get(0).data());
        assertEquals("b", events.get(1).data());
        assertEquals("c", events.get(2).data());
    }

    @Test
    void events_split_across_chunk_boundaries_are_reassembled() {
        var parser = new SseEventParser();
        assertTrue(parser.feed("da").isEmpty());
        assertTrue(parser.feed("ta: he").isEmpty());
        assertTrue(parser.feed("llo\n").isEmpty());
        var events = parser.feed("\n");
        assertEquals(1, events.size());
        assertEquals("hello", events.get(0).data());
    }

    @Test
    void unknownField_is_ignored_and_does_not_trigger_dispatch() {
        var parser = new SseEventParser();
        //Unknown field alone: nothing accumulated, blank line dispatches nothing.
        assertTrue(parser.feed("foo: bar\n\n").isEmpty());
        //Unknown field mixed with data: only the data survives.
        var events = parser.feed("foo: bar\ndata: x\n\n");
        assertEquals(1, events.size());
        assertEquals("x", events.get(0).data());
    }

    @Test
    void leading_utf8_bom_is_skipped() {
        var parser = new SseEventParser();
        var events = parser.feed("﻿" + "data: x\n\n"); // first char is a literal U+FEFF BOM
        assertEquals(1, events.size());
        assertEquals("x", events.get(0).data());
    }

    @Test
    void multiple_consecutive_blank_lines_do_not_dispatch_empty_events() {
        var parser = new SseEventParser();
        var events = parser.feed("data: x\n\n\n\n");
        assertEquals(1, events.size());
    }

    @Test
    void default_parser_uses_the_documented_maximum() {
        assertEquals(SseEventParser.DEFAULT_MAX_EVENT_CHARS, new SseEventParser().maxEventChars());
    }

    @Test
    void maximum_must_be_positive() {
        assertThrows(IllegalArgumentException.class, () -> new SseEventParser(0));
    }

    @Test
    void line_without_terminator_longer_than_the_maximum_fails() {
        var parser = new SseEventParser(16);
        parser.feed("data: 0123456789"); // 16 characters: still accepted
        var failure = assertThrows(ProcessingException.class, () -> parser.feed("A"));
        assertTrue(failure.getMessage().contains("16"), failure.getMessage());
    }

    @Test
    void line_split_across_many_chunks_is_bounded_too() {
        var parser = new SseEventParser(64);
        assertThrows(ProcessingException.class, () -> {
            for (int i = 0; i < 1000; i++) {
                parser.feed("xxxxxxxx");
            }
        });
    }

    @Test
    void data_lines_of_one_event_are_bounded_together() {
        // The kept data and the line being read count together: 20 + 16, then 30 + 16.
        var parser = new SseEventParser(40);
        parser.feed("data: 0123456789\n"); // 10 data characters kept
        parser.feed("data: 0123456789\n");
        parser.feed("data: 0123456789\n");
        assertThrows(ProcessingException.class, () -> parser.feed("data: 0123456789\n"));
    }

    @Test
    void comment_lines_of_one_event_are_bounded_too() {
        var parser = new SseEventParser(32);
        assertThrows(ProcessingException.class, () -> {
            for (int i = 0; i < 10; i++) {
                parser.feed(": 0123456789\n");
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"data\n", "data:\n", ":\n", "data: \n"})
    void empty_kept_lines_of_one_event_are_bounded_too(String line) {
        var parser = new SseEventParser(64);
        String chunk = line.repeat(100);
        assertThrows(ProcessingException.class, () -> parser.feed(chunk));
    }

    @Test
    void the_maximum_applies_per_event_and_is_reset_on_dispatch() {
        var parser = new SseEventParser(32);
        int dispatched = 0;
        for (int i = 0; i < 100; i++) {
            dispatched += parser.feed("data: 0123456789\n\n").size();
        }
        assertEquals(100, dispatched);
    }

    @Test
    void retry_beyond_a_long_is_ignored_and_does_not_end_the_stream() {
        var parser = new SseEventParser();

        var events = parser.feed("retry: 99999999999999999999\ndata: x\n\n");

        assertEquals(1, events.size());
        assertEquals("x", events.getFirst().data());
        assertNull(events.getFirst().retryMillis());
    }
}
