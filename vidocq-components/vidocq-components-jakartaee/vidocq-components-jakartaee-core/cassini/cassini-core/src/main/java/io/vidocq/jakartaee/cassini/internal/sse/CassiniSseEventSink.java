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
import io.vidocq.jakartaee.cassini.spi.http.CassiniStreamingSink;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.SseEventSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Cassini implementation of {@link SseEventSink}: buffers SSE events
 * then exposes the serialized content via {@link #toByteArray()}.
 *
 * <p>Format SSE (RFC §11.1.5) :</p>
 * <pre>
 * id: &lt;id&gt;
 * event: &lt;name&gt;
 * retry: &lt;ms&gt;
 * data: &lt;line1&gt;
 * data: &lt;line2&gt;
 *
 * </pre>
 */
public final class CassiniSseEventSink implements SseEventSink {

    /**
     * The line ends of the SSE format: CRLF, CR or LF (HTML, "Interpreting an event stream"). Splitting on LF only let a
     * lone CR in an event's text start a field or, followed by an empty line, a whole event of its own
     * (vidocq-security-scans#128).
     */
    private static final java.util.regex.Pattern LINE_END = java.util.regex.Pattern.compile("\r\n|\r|\n");

    /** The system property that bounds, in bytes, the events a sink holds for a transport that cannot stream. */
    static final String MAX_BUFFERED = "io.vidocq.cassini.sse.maxBufferedSize";
    /** Default of {@link #MAX_BUFFERED}: 1 MiB. */
    static final int DEFAULT_MAX_BUFFERED = 1024 * 1024;

    private final MessageBodyRegistry registry;
    /** Mode bufferisé (Chappe ou transport sans streaming). */
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    /** Mode streaming (JDK ou transport chunked-capable), {@code null} = mode bufferisé. */
    private final CassiniStreamingSink streamingSink;
    private volatile boolean closed = false;
    /**
     * Held around the write and the flush of one event on the transport, and around a commit: two threads sending to
     * one sink (an application thread and a broadcaster) interleaved their bytes and the chunk framing in the stream of
     * the JDK or servlet transport, which is not thread-safe (vidocq-security-scans#140). {@link #close} does not take
     * it: closing the stream is what ends a write blocked on a client that reads nothing.
     */
    private final java.util.concurrent.locks.ReentrantLock sending = new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.CompletableFuture<Void> closeFuture =
            new java.util.concurrent.CompletableFuture<>();

    public CassiniSseEventSink(MessageBodyRegistry registry) {
        this(registry, null);
    }

    public CassiniSseEventSink(MessageBodyRegistry registry, CassiniStreamingSink streamingSink) {
        this.registry = registry;
        this.streamingSink = streamingSink;
    }

    @Override
    public boolean isClosed() { return closed; }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public CompletionStage<?> send(OutboundSseEvent event) {
        // §11: invoking send on a closed sink throws IllegalStateException
        // (TCK sseeventsink#closeTest).
        if (closed) throw new IllegalStateException("SseEventSink is closed");
        // M2i: the transport write end died (client disconnected) — flip to
        // closed so server-side loops polling isClosed() terminate
        // (TCK sseeventsource#closeTest), and report the failure on the stage.
        if (streamingSink != null && !streamingSink.isOpen()) {
            closed = true;
            return CompletableFuture.failedFuture(
                    new IOException("SSE connection closed by the client"));
        }
        try {
            byte[] chunk = serializeEvent(event);
            if (streamingSink != null) {
                return write(chunk);
            }
            if (buffer.size() + (long) chunk.length > maxBuffered()) {
                // Held until the application closes the sink, the events of a transport that cannot stream grew
                // with every send of a broadcaster, and never failed it (vidocq-security-scans#139).
                closeBuffered();
                return CompletableFuture.failedFuture(new IOException("The SSE events held for a transport that "
                        + "cannot stream exceed " + maxBuffered() + " bytes (system property " + MAX_BUFFERED + ")"));
            }
            buffer.write(chunk);
        } catch (IOException e) {
            CompletableFuture<Object> failed = new CompletableFuture<>();
            failed.completeExceptionally(e);
            return failed;
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Writes and flushes one serialized event, the next one waiting until it is on the transport. */
    private CompletionStage<?> write(byte[] chunk) {
        sending.lock();
        try {
            CompletableFuture<Void> written = streamingSink.writeChunk(chunk)
                    .thenCompose(_ -> streamingSink.flush()).toCompletableFuture();
            written.exceptionally(_ -> null).join();
            return written.whenComplete((r, t) -> { if (t != null) closed = true; });
        } finally {
            sending.unlock();
        }
    }

    /**
     * The id or the name of an event, which the format gives one line: refused with a line break, which would end the
     * field and start another, or an event (vidocq-security-scans#128).
     */
    private static String oneLine(String field, String value) {
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("The " + field + " of an SSE event holds a line break");
        }
        return value;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private byte[] serializeEvent(OutboundSseEvent event) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StringBuilder header = new StringBuilder();
        if (event.getComment() != null) {
            for (String line : LINE_END.split(event.getComment(), -1)) {
                header.append(": ").append(line).append('\n');
            }
        }
        if (event.getId() != null) header.append("id: ").append(oneLine("id", event.getId())).append('\n');
        if (event.getName() != null) header.append("event: ").append(oneLine("name", event.getName())).append('\n');
        if (event.isReconnectDelaySet()) {
            header.append("retry: ").append(event.getReconnectDelay()).append('\n');
        }
        out.write(header.toString().getBytes(StandardCharsets.UTF_8));

        Object data = event.getData();
        if (data != null) {
            Class<?> type = event.getType() != null ? event.getType() : data.getClass();
            java.lang.reflect.Type gt = event.getGenericType() != null ? event.getGenericType() : type;
            MediaType mt = event.getMediaType();
            MessageBodyWriter w = registry.findWriter(type, gt, new Annotation[0], mt)
                    .orElseThrow(() -> new IllegalStateException(
                            "No MessageBodyWriter for SSE event type=" + type + " mt=" + mt));
            ByteArrayOutputStream tmp = new ByteArrayOutputStream();
            MultivaluedMap<String, Object> hdrs = new MultivaluedHashMap<>();
            w.writeTo(data, type, gt, new Annotation[0], mt, hdrs, tmp);
            String serialized = new String(tmp.toByteArray(), StandardCharsets.UTF_8);
            for (String line : LINE_END.split(serialized, -1)) {
                out.write(("data: " + line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        out.write('\n');
        return out.toByteArray();
    }

    private static int maxBuffered() {
        Integer configured = Integer.getInteger(MAX_BUFFERED);
        return configured == null || configured <= 0 ? DEFAULT_MAX_BUFFERED : configured;
    }

    /**
     * Closes a sink that holds its events for a transport that cannot stream: the events held so far are sent. Run
     * when the client goes away, and when the events outgrow their bound.
     */
    public void closeBuffered() {
        closed = true;
        closeFuture.complete(null);
    }

    @Override
    public void close() throws IOException {
        closed = true;
        if (streamingSink != null) {
            streamingSink.close();
        }
        closeFuture.complete(null);
    }

    /** True if this sink pushes events directly to the wire (no buffering). */
    public boolean isStreaming() { return streamingSink != null; }

    /**
     * M2i: forces the lazy streaming commit (transport-side) when the resource
     * method returns normally without having produced any event yet — the
     * broadcaster pattern: register the sink, return, events come later from
     * another thread. A flush on the transport sink commits the chunked
     * response so the connection stays open for those future events.
     */
    public void commitStreaming() {
        if (streamingSink == null) return;
        sending.lock();
        try {
            if (!closed && streamingSink.isOpen()) streamingSink.flush();
        } finally {
            sending.unlock();
        }
    }

    /**
     * Blocks the current virtual thread until {@link #close()} is called.
     * No-op if the sink is already closed. Allows SSE resource methods to close
     * the sink asynchronously (from a background thread).
     */
    public void awaitClose() {
        if (closed) return;
        try { closeFuture.get(); }
        catch (InterruptedException _) { Thread.currentThread().interrupt(); }
        catch (java.util.concurrent.ExecutionException _) { /* the close future never fails */ }
    }

    public byte[] toByteArray() { return buffer.toByteArray(); }
}
