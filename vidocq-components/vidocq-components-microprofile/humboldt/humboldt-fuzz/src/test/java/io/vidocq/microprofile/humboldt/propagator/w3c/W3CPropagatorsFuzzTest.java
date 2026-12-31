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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.baggage.BaggageEntry;
import io.opentelemetry.api.baggage.BaggageEntryMetadata;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

/**
 * Whatever a {@code traceparent}, {@code tracestate} or {@code baggage} header holds, extraction throws nothing,
 * keeps within the limits of the W3C specifications, and what it reads is written back as a valid header that reads
 * the same.
 */
class W3CPropagatorsFuzzTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    /** W3C Trace Context, 3.2: a later version may append fields, version 00 may not, {@code ff} is forbidden. */
    private static final Pattern PARENT = Pattern.compile(
            "([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(-.*)?", Pattern.DOTALL);

    /** W3C Trace Context, 3.3: what may be in a list member. */
    private static final Pattern STATE_KEY = Pattern.compile("[a-z0-9][a-z0-9_\\-*/@]{0,255}");
    private static final Pattern STATE_VALUE = Pattern.compile("[ -+\\--<>-~]{0,255}[!-+\\--<>-~]");
    /** A member every reading of the grammar accepts: it is passed on as it came. */
    private static final Pattern PLAIN_MEMBER = Pattern.compile("([a-z][a-z0-9_\\-*/]{0,255})=([!-+\\--<>-~]{1,256})");

    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    private static final int MAX_STATE_MEMBERS = 32;
    private static final int MAX_BAGGAGE_MEMBERS = 64;
    private static final int MAX_BAGGAGE_LENGTH = 8192;

    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier.get(key);
        }
    };

    /** What the baggage parser of OpenTelemetry logs, counted instead of printed. */
    private static final AtomicInteger LOGGED = new AtomicInteger();
    private static final Logger PARSER = Logger.getLogger("io.opentelemetry.api.baggage.propagation.Parser");

    static {
        PARSER.setUseParentHandlers(false);
        PARSER.addHandler(new Handler() {
            @Override
            public void publish(LogRecord logged) {
                LOGGED.incrementAndGet();
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        });
    }

    @DictionaryEntries({"00-", "01-", "ff-", "-01", "-", "0000000000000000", "4bf92f3577b34da6a3ce929d0e0e4736",
            "00f067aa0ba902b7"})
    @FuzzTest
    void traceparent(byte[] input) {
        String header = new String(input, ISO_8859_1);
        SpanContext read = span(extract(Map.of("traceparent", header)));
        Matcher expected = PARENT.matcher(header);
        boolean valid = expected.matches()
                && !"ff".equals(expected.group(1))
                && !("00".equals(expected.group(1)) && expected.group(5) != null)
                && !expected.group(2).equals("0".repeat(32))
                && !expected.group(3).equals("0".repeat(16));

        assertEquals(valid, read.isValid(), header);
        Map<String, String> written = inject(extract(Map.of("traceparent", header)));
        if (!valid) {
            assertEquals(Map.of(), written);
            return;
        }
        assertEquals(expected.group(2), read.getTraceId());
        assertEquals(expected.group(3), read.getSpanId());
        assertEquals(expected.group(4), read.getTraceFlags().asHex());
        assertTrue(read.isRemote());
        assertEquals(Map.of("traceparent",
                "00-" + expected.group(2) + "-" + expected.group(3) + "-" + expected.group(4)), written);
        assertEquals(read, span(extract(written)));
    }

    @DictionaryEntries({",", "=", " ", "\t", "@", "a=1", "k1=v,", "vendor@system=", "*", "/"})
    @FuzzTest
    void tracestate(byte[] input) {
        String header = new String(input, ISO_8859_1);
        checkTraceState(header);
        // past the 512 characters and the 32 members
        checkTraceState((header + ",").repeat(1 + 4096 / (header.length() + 1)));
    }

    @DictionaryEntries({",", "=", ";", " ", "\t", "%", "%0D%0A", "%C3%A9", "%ED%A0%80", "k=v", "a=1;p=2,"})
    @FuzzTest
    void baggage(byte[] input) {
        String header = new String(input, ISO_8859_1);
        checkBaggage(header);
        checkBaggage((header + ",").repeat(1 + 2 * MAX_BAGGAGE_LENGTH / (header.length() + 1)));
    }

    /** Baggage an application built, maybe from a request: it is sent as a valid header, and reads back as it was. */
    @FuzzTest
    void outgoingBaggage(FuzzedDataProvider data) {
        int entries = data.consumeInt(1, 80);
        BaggageBuilder builder = Baggage.builder();
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < entries && (i == 0 || data.remainingBytes() > 0); i++) {
            String key = data.consumeAsciiString(16);
            String metadata = data.consumeAsciiString(16);
            // char by char, not a string: a lone surrogate included
            StringBuilder chars = new StringBuilder();
            for (int length = data.consumeInt(0, 300); length > 0 && data.remainingBytes() > 0; length--) {
                chars.append(data.consumeChar());
            }
            String value = chars.toString();
            builder.put(key, value, BaggageEntryMetadata.create(metadata));
            values.put(key, encodable(value));
        }
        Map<String, String> written = inject(Context.root().with(builder.build()));

        String header = written.getOrDefault("baggage", "");
        checkHeader(header);
        Baggage back = Baggage.fromContext(extract(written));
        back.forEach((key, entry) -> assertEquals(values.get(key), entry.getValue(), key));
    }

    private static void checkTraceState(String header) {
        Map<String, String> headers = Map.of("traceparent", TRACEPARENT, "tracestate", header);
        SpanContext read = span(extract(headers));
        // a tracestate that cannot be read never costs the trace
        assertTrue(read.isValid());
        Map<String, String> state = new LinkedHashMap<>(read.getTraceState().asMap());
        assertTrue(state.size() <= MAX_STATE_MEMBERS, header);
        state.forEach((key, value) -> {
            assertTrue(STATE_KEY.matcher(key).matches(), key);
            assertTrue(STATE_VALUE.matcher(value).matches(), value);
        });

        Map<String, String> written = inject(extract(headers));
        String back = written.getOrDefault("tracestate", "");
        back.chars().forEach(c -> assertTrue(c >= 0x20 && c < 0x7f, back));
        assertEquals(read, span(extract(written)));

        List<String> plain = plainMembers(header);
        if (plain != null) {
            assertEquals(String.join(",", plain), back, header);
        }
    }

    /** The members of a list that leaves no room to differ, or {@code null} for any other. */
    private static List<String> plainMembers(String header) {
        List<String> members = new ArrayList<>();
        Map<String, String> keys = new HashMap<>();
        for (String part : header.split(",", -1)) {
            String member = part.replaceAll("^[ \t]+|[ \t]+$", "");
            Matcher matcher = PLAIN_MEMBER.matcher(member);
            if (!matcher.matches() || keys.put(matcher.group(1), matcher.group(2)) != null
                    || keys.size() > MAX_STATE_MEMBERS) {
                return null;
            }
            members.add(member);
        }
        return members;
    }

    private static void checkBaggage(String header) {
        LOGGED.set(0);
        Baggage read = Baggage.fromContext(extract(Map.of("baggage", header)));
        assertEquals(0, LOGGED.get(), header);
        // what cannot be read is left out in silence, and nothing else is: the bare propagator reads the same
        assertEquals(Baggage.fromContext(W3CBaggagePropagator.getInstance()
                .extract(Context.root(), Map.of("baggage", header), GETTER)).asMap(), read.asMap(), header);
        assertTrue(read.size() <= MAX_BAGGAGE_MEMBERS, header);
        read.forEach((key, entry) -> {
            // the parser also takes a ';' or a '=' in a key: such an entry is read, and not sent
            key.chars().forEach(c -> assertTrue(c > 0x20 && c < 0x7f && c != ',', key));
            entry.getMetadata().getValue().chars().forEach(c -> assertTrue(c == '\t' || (c >= 0x20 && c < 0x7f), key));
        });

        Map<String, String> written = inject(extract(Map.of("baggage", header)));
        checkHeader(written.getOrDefault("baggage", ""));
        Map<String, BaggageEntry> back = Baggage.fromContext(extract(written)).asMap();
        back.forEach((key, entry) -> assertEquals(read.asMap().get(key), entry, header));
        // escaping writes a character as three at most: a third of the limit loses nothing
        if (header.length() <= MAX_BAGGAGE_LENGTH / 3) {
            Map<String, BaggageEntry> sendable = new HashMap<>(read.asMap());
            sendable.keySet().removeIf(key -> !TOKEN.matcher(key).matches());
            assertEquals(sendable, back, header);
        }
    }

    private static void checkHeader(String header) {
        assertTrue(header.length() <= MAX_BAGGAGE_LENGTH, () -> header.length() + " characters");
        header.chars().forEach(c -> assertTrue(c == '\t' || (c >= 0x20 && c < 0x7f), header));
        if (header.isEmpty()) return;
        String[] members = header.split(",", -1);
        assertTrue(members.length <= MAX_BAGGAGE_MEMBERS, header);
        for (String member : members) {
            assertTrue(TOKEN.matcher(member.substring(0, Math.max(0, member.indexOf('=')))).matches(), header);
        }
    }

    private static String encodable(String value) {
        return value.codePoints()
                .map(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE ? 0xFFFD : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    private static Context extract(Map<String, String> headers) {
        return W3CPropagators.textMap().extract(Context.root(), headers, GETTER);
    }

    private static Map<String, String> inject(Context context) {
        Map<String, String> headers = new LinkedHashMap<>();
        W3CPropagators.textMap().inject(context, headers, Map::put);
        return headers;
    }

    private static SpanContext span(Context context) {
        return Span.fromContext(context).getSpanContext();
    }
}
