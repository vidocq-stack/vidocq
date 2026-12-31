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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLSession;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

import io.vidocq.microprofile.cyrano.internal.sse.SseEventParser.SseEventData;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.sse.InboundSseEvent;

/**
 * Whatever a server sends as an event stream, Cyrano reads the events the WHATWG rules give ("Server-sent events",
 * interpreting an event stream), however the network cuts the stream, and keeps no more of it than the maximum of one
 * event.
 */
class SseFuzzTest {

    /**
     * The events of a stream are those of a second, naive reading of the rules: split into lines, one blank line per
     * event. Cyrano also dispatches an event that has no data (MP Rest Client TCK, comment-only events).
     */
    @DictionaryEntries({"data:", "data: ", "event:", "id:", "retry:", "retry: 1", ":", "\uFEFF", " ",
            "99999999999999999999"})
    @FuzzTest
    void specification(byte[] input) {
        String stream = new String(input, UTF_8);
        assertEquals(reference(stream), new SseEventParser().feed(stream));
    }

    /**
     * The events read, and whether the stream fails, do not depend on how the stream is cut into chunks. A chunk that
     * makes the stream fail gives none of its events: of a stream that fails, the events are the first of those read
     * one character at a time.
     */
    @DictionaryEntries({"data:", "event:", "id:", "retry:", ":"})
    @FuzzTest
    void chunking(FuzzedDataProvider data) {
        int max = data.consumeInt(1, 64);
        byte[] sizes = data.consumeBytes(data.consumeInt(1, 16));
        String stream = data.consumeRemainingAsString();

        Outcome each = read(stream, max, new byte[0], 1);
        for (Outcome cut : List.of(read(stream, max, sizes, 1), read(stream, max, new byte[0], Integer.MAX_VALUE))) {
            assertEquals(each.failed(), cut.failed());
            List<SseEventData> expected = cut.failed()
                    ? each.events().subList(0, Math.min(cut.events().size(), each.events().size()))
                    : each.events();
            assertEquals(expected, cut.events());
        }
    }

    /** The events of a body cut anywhere into buffers, inside a UTF-8 sequence too, reach the subscriber. */
    @DictionaryEntries({"data:", "event:", "id:", "retry:", ":", "\u00e9", "\u20ac"})
    @FuzzTest
    void publisher(FuzzedDataProvider data) throws InterruptedException, ExecutionException, TimeoutException {
        byte[] sizes = data.consumeBytes(data.consumeInt(1, 16));
        boolean direct = data.consumeBoolean();
        byte[] body = data.consumeRemainingAsBytes();

        List<List<ByteBuffer>> items = new ArrayList<>();
        int at = 0;
        for (int i = 0; at < body.length; i++) {
            int size = sizes.length == 0 ? body.length : sizes[i % sizes.length] & 0x1f;
            int length = Math.min(size == 0 ? 1 : size, body.length - at);
            ByteBuffer buffer = direct ? ByteBuffer.allocateDirect(length) : ByteBuffer.allocate(length);
            buffer.put(body, at, length).flip();
            items.add(List.of(buffer));
            at += length;
        }

        List<List<Object>> expected = reference(new String(body, UTF_8)).stream()
                .map(e -> Arrays.<Object>asList(e.name(), e.id(), e.comment(), e.data(), e.retryMillis())).toList();
        assertEquals(expected, publish(items));
    }

    /**
     * A server that repeats the same text for ever: the parser holds no more than the maximum of one event, or ends
     * the stream.
     */
    @DictionaryEntries({"data:", "data: ", "event:", "id:", "retry:", ":"})
    @FuzzTest
    void endless(FuzzedDataProvider data) {
        int max = data.consumeInt(16, 512);
        String unit = data.consumeRemainingAsString();
        if (unit.isEmpty() || unit.length() > 256) {
            return;
        }
        SseEventParser parser = new SseEventParser(max);
        for (long fed = 0; fed <= 8L * max; fed += unit.length()) {
            try {
                parser.feed(unit);
            } catch (ProcessingException _) {
                return;
            }
            assertBounded(parser, max);
        }
        assertTrue(unit.indexOf('\n') >= 0 || unit.indexOf('\r') >= 0, "a line that never ends was accepted");
    }

    private static void assertBounded(SseEventParser parser, int max) {
        StringBuilder line = (StringBuilder) state(parser, "lineBuffer");
        long kept = line.length();
        for (String name : List.of("dataLines", "commentLines")) {
            for (Object value : (List<?>) state(parser, name)) {
                kept += ((String) value).length() + 1L;
            }
        }
        assertTrue(kept <= max, "characters of the pending event: " + kept + " > " + max);
        assertTrue(line.capacity() <= 2 * max + 16, "line buffer: " + line.capacity() + " for " + max);
        for (String name : List.of("eventName", "lastEventId")) {
            String value = (String) state(parser, name);
            assertTrue(value == null || value.length() <= max, name);
        }
    }

    private static Object state(SseEventParser parser, String name) {
        try {
            Field field = SseEventParser.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(parser);
        } catch (ReflectiveOperationException e) {
            throw new LinkageError(e.getMessage(), e);
        }
    }

    private record Outcome(List<SseEventData> events, boolean failed) {
    }

    /** Feeds {@code stream} in chunks of the given sizes, or of {@code otherwise} characters without sizes. */
    private static Outcome read(String stream, int max, byte[] sizes, int otherwise) {
        SseEventParser parser = new SseEventParser(max);
        List<SseEventData> events = new ArrayList<>();
        int at = 0;
        try {
            for (int i = 0; at < stream.length(); i++) {
                int size = sizes.length == 0 ? otherwise : sizes[i % sizes.length] & 0x1f;
                if (size == 0) { // an empty chunk, then one character, so that the stream goes on
                    events.addAll(parser.feed(""));
                    size = 1;
                }
                int end = (int) Math.min(stream.length(), at + (long) size);
                events.addAll(parser.feed(stream.substring(at, end)));
                at = end;
            }
        } catch (ProcessingException _) {
            return new Outcome(events, true);
        }
        return new Outcome(events, false);
    }

    private static List<SseEventData> reference(String stream) {
        String text = stream.startsWith("\uFEFF") ? stream.substring(1) : stream;
        String[] lines = text.split("\r\n|\r|\n", -1);
        List<SseEventData> events = new ArrayList<>();
        String id = null;
        String name = null;
        Long retry = null;
        List<String> data = new ArrayList<>();
        List<String> comments = new ArrayList<>();
        boolean pending = false;
        // The last piece has no terminator: it is not a line.
        for (int i = 0; i < lines.length - 1; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                if (pending) {
                    events.add(new SseEventData(name, id, joined(comments), joined(data), retry));
                    name = null;
                    retry = null;
                    data.clear();
                    comments.clear();
                    pending = false;
                }
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            boolean known = true;
            if (colon == 0) {
                comments.add(value);
            } else if (field.equals("data")) {
                data.add(value);
            } else if (field.equals("event")) {
                name = value;
            } else if (field.equals("id") && value.indexOf('\0') < 0) {
                id = value;
            } else if (field.equals("retry") && value.matches("[0-9]+") && fitsLong(value)) {
                retry = Long.valueOf(value);
            } else {
                known = false;
            }
            pending |= known;
        }
        return events;
    }

    private static boolean fitsLong(String digits) {
        return new java.math.BigInteger(digits).bitLength() < Long.SIZE;
    }

    private static String joined(List<String> lines) {
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    // ---------------------------------------------------------------- the publisher, without a network

    private static List<List<Object>> publish(List<List<ByteBuffer>> items)
            throws InterruptedException, ExecutionException, TimeoutException {
        SseDataDeserializer deserializer = new SseDataDeserializer(null);
        SseEventPublisher<InboundSseEvent> publisher = new SseEventPublisher<>(
                () -> CompletableFuture.completedFuture(response(items)),
                raw -> new InboundSseEventImpl(raw, deserializer),
                event -> event);
        List<List<Object>> received = new ArrayList<>();
        CompletableFuture<List<List<Object>>> done = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(InboundSseEvent event) {
                received.add(Arrays.asList(event.getName(), event.getId(), event.getComment(), event.readData(),
                        event.isReconnectDelaySet() ? event.getReconnectDelay() : null));
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(received);
            }
        });
        return done.get(30, TimeUnit.SECONDS);
    }

    /** A response whose body hands out one item of {@code items} per request. */
    private static HttpResponse<Flow.Publisher<List<ByteBuffer>>> response(List<List<ByteBuffer>> items) {
        Flow.Publisher<List<ByteBuffer>> body = subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private int next;
            private long demand;
            private boolean emitting;
            private boolean ended;

            @Override
            public void request(long n) {
                demand += n;
                if (emitting) {
                    return;
                }
                emitting = true;
                while (!ended && demand > 0 && next < items.size()) {
                    demand--;
                    subscriber.onNext(items.get(next++));
                }
                if (!ended && next == items.size()) {
                    ended = true;
                    subscriber.onComplete();
                }
                emitting = false;
            }

            @Override
            public void cancel() {
                ended = true;
            }
        });
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return 200;
            }

            @Override
            public HttpRequest request() {
                return null;
            }

            @Override
            public Optional<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(Map.of(), (name, value) -> true);
            }

            @Override
            public Flow.Publisher<List<ByteBuffer>> body() {
                return body;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return URI.create("http://localhost/events");
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }
}
