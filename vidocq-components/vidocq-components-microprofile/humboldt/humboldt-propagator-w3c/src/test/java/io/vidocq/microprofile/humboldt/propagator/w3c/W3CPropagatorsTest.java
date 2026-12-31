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
package io.vidocq.microprofile.humboldt.propagator.w3c;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageEntryMetadata;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class W3CPropagatorsTest {

    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String SPAN_ID = "b7ad6b7169203331";

    private final TextMapPropagator propagator = W3CPropagators.textMap();

    private static final TextMapSetter<Map<String, String>> SETTER = Map::put;

    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    @Test
    void composite_advertises_both_field_sets() {
        Set<String> fields = Set.copyOf(propagator.fields());
        assertTrue(fields.contains("traceparent"), "must publish header traceparent");
        assertTrue(fields.contains("tracestate"), "must publish header tracestate");
        assertTrue(fields.contains("baggage"), "must publish header baggage");
    }

    @Test
    void inject_traceparent_w3c_format() {
        SpanContext ctx = SpanContext.create(TRACE_ID, SPAN_ID,
                TraceFlags.getSampled(), TraceState.getDefault());
        Context withSpan = Context.root().with(Span.wrap(ctx));
        Map<String, String> headers = new HashMap<>();

        propagator.inject(withSpan, headers, SETTER);

        String tp = headers.get("traceparent");
        assertNotNull(tp);
        assertEquals("00-" + TRACE_ID + "-" + SPAN_ID + "-01", tp,
                "W3C traceparent must be version-traceid-spanid-flags (55 chars)");
    }

    @Test
    void extract_traceparent_restores_span_context() {
        Map<String, String> headers = new HashMap<>();
        headers.put("traceparent", "00-" + TRACE_ID + "-" + SPAN_ID + "-01");

        Context extracted = propagator.extract(Context.root(), headers, GETTER);
        SpanContext sc = Span.fromContext(extracted).getSpanContext();
        assertEquals(TRACE_ID, sc.getTraceId());
        assertEquals(SPAN_ID, sc.getSpanId());
        assertTrue(sc.isSampled());
        assertTrue(sc.isRemote(), "extracted SpanContext must be marked remote");
    }

    @Test
    void baggage_roundtrip() {
        Baggage b = Baggage.builder().put("user.id", "u-42").put("tenant", "vidocq").build();
        Context source = Context.root().with(b);

        Map<String, String> headers = new HashMap<>();
        propagator.inject(source, headers, SETTER);
        assertNotNull(headers.get("baggage"));

        Context target = propagator.extract(Context.root(), headers, GETTER);
        Baggage restored = Baggage.fromContext(target);
        assertEquals("u-42", restored.getEntryValue("user.id"));
        assertEquals("vidocq", restored.getEntryValue("tenant"));
    }

    /**
     * A baggage value an application cut in the middle of a surrogate pair has no UTF-8 form. It is sent with U+FFFD
     * in that place, as such bytes read back, and does not fail the outgoing request (BUG-20261224-71).
     */
    @Test
    void a_baggage_value_with_an_unpaired_surrogate_is_injected() {
        Baggage b = Baggage.builder()
                .put("cut", "a\uD83D", BaggageEntryMetadata.create("p=1"))
                .put("low", "\uDE00b")
                .put("pair", "\uD83D\uDE00")
                .build();
        Map<String, String> headers = new HashMap<>();

        propagator.inject(Context.root().with(b), headers, SETTER);

        Baggage restored = Baggage.fromContext(propagator.extract(Context.root(), headers, GETTER));
        assertEquals("a\uFFFD", restored.getEntryValue("cut"));
        assertEquals("p=1", restored.asMap().get("cut").getMetadata().getValue());
        assertEquals("\uFFFDb", restored.getEntryValue("low"));
        assertEquals("\uD83D\uDE00", restored.getEntryValue("pair"));
    }

    /**
     * W3C Baggage: a key is a token. One that holds a separator would be read back as other members, so the entry is
     * not sent (BUG-20261224-76).
     */
    @Test
    void a_baggage_key_that_is_not_a_token_is_not_injected() {
        Baggage b = Baggage.builder()
                .put("page=1,admin", "true")
                .put("a;b", "1")
                .put("a b", "1")
                .put("kept.key-1", "v")
                .build();
        Map<String, String> headers = new HashMap<>();

        propagator.inject(Context.root().with(b), headers, SETTER);

        assertEquals("kept.key-1=v", headers.get("baggage"));
    }

    /**
     * A member that cannot be read is left out without a word: a request header must not choose how many lines the
     * log gets (BUG-20261224-77).
     */
    @Test
    void unreadable_baggage_members_are_not_logged() {
        Logger parser = Logger.getLogger("io.opentelemetry.api.baggage.propagation.Parser");
        List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logged) {
                records.add(logged);
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        parser.addHandler(handler);
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("baggage", "a=%zz,b=1;\"x\",c=%4g ;p,ok=2;p=1,d=%,e=100%25");

            Baggage read = Baggage.fromContext(propagator.extract(Context.root(), headers, GETTER));

            assertEquals(List.of(), records);
            assertEquals(Set.of("ok", "d", "e"), read.asMap().keySet());
            assertEquals("p=1", read.asMap().get("ok").getMetadata().getValue());
        } finally {
            parser.removeHandler(handler);
        }
    }

    @Test
    void get_singleton_is_stable() {
        org.junit.jupiter.api.Assertions.assertSame(
                W3CPropagators.get(), W3CPropagators.get());
        org.junit.jupiter.api.Assertions.assertSame(
                W3CPropagators.textMap(), W3CPropagators.textMap());
    }

    /**
     * A crafted {@code tracestate} (a long run of spaces with no comma after it) must not make extraction quadratic:
     * an unauthenticated request header reaches it (GHSA-ccrj-gw8r-854m, fixed in OpenTelemetry Java 1.67.0).
     */
    @Test
    void crafted_tracestate_is_extracted_in_linear_time() {
        Map<String, String> headers = new HashMap<>();
        headers.put("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        headers.put("tracestate", "vendor=value" + " ".repeat(100_000) + "x");

        Context extracted = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> propagator.extract(Context.root(), headers, GETTER));

        assertTrue(Span.fromContext(extracted).getSpanContext().isValid());
    }
}
