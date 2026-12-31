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
package io.vidocq.transport.chappe.http;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;

/**
 * InputStream decoding chunked transfer encoding (RFC 9112, Section 7.1).
 * <p>
 * Format: {@code chunk-size(hex) CRLF chunk-data CRLF}, terminated by a chunk of size 0.
 * Trailer fields after the terminal chunk (RFC 9112 §7.1.2) are parsed and
 * delivered to the optional consumer, mirroring the HTTP/2 trailers path
 * ({@code Request.trailers()}).
 * <p>
 * Framing is read as RFC 9112 §7.1 writes it, with no leniency: every line ends with CRLF, never a bare LF, and a
 * bare CR fails it; the chunk data is followed by CRLF and nothing else; a chunk-size line holds at least one hex
 * digit, and its extensions follow their grammar ({@link ChunkSizeLine}); a stream that ends before the empty line
 * closing the trailer section is a body cut short. A front proxy that parses the same body strictly then never finds
 * another message boundary than Chappe does (BUG-20261205-85).
 * <p>
 * The body is counted as it is on the wire against {@code maxBodySize} (CHAPPE-020): chunk data,
 * size lines with their extensions, CRLFs and the trailer section. A chunk's data is counted when
 * its size line is read, so a chunk that would take the body past the cap fails before any of its
 * data is read. One chunk-size line and one trailer line are each bounded by
 * {@link #MAX_CHUNK_LINE_LENGTH}, whatever the cap. The drain of a body the handler left unread
 * bounds the same wire count with its own budget (CHAPPE-021). A failed read is final: every later
 * read rethrows the same exception.
 * <p>
 * Chunk data is read from a channel that bounds each read, so a slow upload that progresses is served. Framing
 * brings the handler no data: each framing element (the line end after a chunk's data, a chunk-size line with its
 * extensions, the trailer section) is read from a {@linkplain TimedReadChannel#total total} channel restarted at
 * its start, and must arrive whole within its timeout (BUG-20261204-05).
 */
final class ChunkedInputStream extends RequestBodyInputStream {

    /**
     * Longest chunk-size line (size, extensions, CRLF) or trailer line accepted, in bytes. It matches
     * the default {@code maxHeaderSize}: no legitimate line comes close, and the trailer parser must
     * not buffer a line without bound under a large {@code maxRequestSize}.
     */
    static final int MAX_CHUNK_LINE_LENGTH = 8192;

    /** Most bytes of a trailer section when none is given: the default {@code maxHeaderSize}. */
    static final int DEFAULT_MAX_TRAILER_SECTION_SIZE = 8192;

    /** Most fields of a trailer section, as of a request head (BUG-20261205-84). */
    static final int MAX_TRAILER_FIELDS = HttpRequestParser.MAX_HEADER_COUNT;

    /**
     * The fields, lower-cased, that frame the message, route it or control the connection: their value is needed
     * before the content, so only the header section may carry them (RFC 9110 §6.5.1). Sent as trailers they are
     * read, counted against the bounds of the section, and dropped (BUG-20261205-85).
     */
    static final Set<String> HEADER_SECTION_ONLY = Set.of(
            "content-length",
            "transfer-encoding",
            "host",
            "connection",
            "keep-alive",
            "proxy-connection",
            "te",
            "trailer",
            "upgrade");

    private enum ChunkState {
        READ_SIZE,
        READ_DATA,
        READ_DATA_CRLF,
        DONE
    }

    private final ByteBuffer buffer;
    /** The channel chunk data is read from: each read bounded on its own, so a slow upload that progresses is served. */
    private ReadableByteChannel channel;
    /**
     * The channel framing is read from, its deadline restarted at each framing element (BUG-20261204-05); {@code
     * null} when framing is read from {@link #channel}, as it is during the drain.
     */
    private TimedReadChannel framing;
    /** Where the current framing element is read from: {@link #framing} restarted, or {@link #channel}. */
    private ReadableByteChannel framingSource;

    private final Consumer<Headers> trailersConsumer;
    private final long maxBodySize;
    /** Most bytes of the trailer section, its CRLFs included (BUG-20261205-84). */
    private final int maxTrailerSectionSize;

    private ChunkState chunkState = ChunkState.READ_SIZE;
    private long chunkRemaining;
    /** Body bytes counted so far: framing bytes read and chunk sizes announced (CHAPPE-020). */
    private long wireBytes;
    /** The failure of an earlier read, rethrown by every later read. */
    private IOException failure;
    /** Most {@link #wireBytes} the drain lets this body reach (CHAPPE-021); no bound until it starts. */
    private long drainLimit = Long.MAX_VALUE;
    /** The drain budget {@link #drainLimit} was set from, for the failure message. */
    private long drainBudget;

    ChunkedInputStream(ByteBuffer buffer, ReadableByteChannel channel) {
        this(buffer, channel, null, Long.MAX_VALUE);
    }

    ChunkedInputStream(
            ByteBuffer buffer, ReadableByteChannel channel, Consumer<Headers> trailersConsumer, long maxBodySize) {
        this(buffer, channel, null, trailersConsumer, maxBodySize);
    }

    ChunkedInputStream(
            ByteBuffer buffer,
            ReadableByteChannel channel,
            TimedReadChannel framing,
            Consumer<Headers> trailersConsumer,
            long maxBodySize) {
        this(buffer, channel, framing, trailersConsumer, maxBodySize, DEFAULT_MAX_TRAILER_SECTION_SIZE);
    }

    /**
     * @param framing a {@linkplain TimedReadChannel#total total} channel over the connection, whose deadline bounds
     *     each framing element as a whole (BUG-20261204-05); {@code null} reads framing from {@code channel}
     * @param maxTrailerSectionSize most bytes of the trailer section, its CRLFs included: the request's {@code
     *     maxHeaderSize}, as for its head (BUG-20261205-84)
     */
    ChunkedInputStream(
            ByteBuffer buffer,
            ReadableByteChannel channel,
            TimedReadChannel framing,
            Consumer<Headers> trailersConsumer,
            long maxBodySize,
            int maxTrailerSectionSize) {
        this.buffer = buffer;
        this.channel = channel;
        this.framing = framing;
        this.framingSource = channel;
        this.trailersConsumer = trailersConsumer;
        this.maxBodySize = maxBodySize;
        this.maxTrailerSectionSize = maxTrailerSectionSize;
    }

    /** The drain reads the rest, framing included, from {@code channel}, whose deadline covers it all. */
    @Override
    void readRestFrom(ReadableByteChannel channel) {
        this.channel = channel;
        this.framing = null;
        this.framingSource = channel;
    }

    /**
     * Starts a framing element: the line end after a chunk's data, a chunk-size line with its extensions, or the
     * trailer section. Each must arrive whole within the framing channel's timeout, the wait for its first byte
     * included: framing brings the handler no data, so a bound on each read would let a client drip up to {@link
     * #MAX_CHUNK_LINE_LENGTH} bytes of one size line, or {@code maxBodySize} bytes of trailers, one byte just under
     * the timeout at a time (BUG-20261204-05).
     */
    private void beginFraming() {
        framingSource = framing != null ? framing.restart() : channel;
    }

    @Override
    int readByte() throws IOException {
        if (failure != null) throw failure;
        try {
            checkDrainLimit();
            return decodeByte();
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    @Override
    int readBytes(byte[] b, int off, int len) throws IOException {
        if (failure != null) throw failure;
        try {
            checkDrainLimit();
            return decodeBytes(b, off, len);
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    /**
     * Counts the rest of the body, as it is on the wire, against the drain budget (CHAPPE-021). The
     * data of the current chunk was counted when its size line was read, so what the handler left of
     * it counts against the budget too: a read fails at once when that rest alone exceeds it.
     */
    @Override
    void limitRemainingWireBytes(long maxBytes) {
        long consumed = wireBytes - chunkRemaining;
        drainBudget = maxBytes;
        drainLimit = maxBytes > Long.MAX_VALUE - consumed ? Long.MAX_VALUE : consumed + maxBytes;
    }

    private void checkDrainLimit() throws DrainBudgetExceededException {
        if (wireBytes > drainLimit) throw new DrainBudgetExceededException(drainBudget);
    }

    private int decodeByte() throws IOException {
        if (chunkState == ChunkState.DONE) return -1;

        while (true) {
            switch (chunkState) {
                case READ_SIZE -> {
                    readChunkSize();
                    if (chunkState == ChunkState.DONE) return -1;
                }
                case READ_DATA -> {
                    if (chunkRemaining > 0) {
                        if (!ensureData()) throw truncated();
                        chunkRemaining--;
                        return buffer.get() & 0xFF;
                    }
                    chunkState = ChunkState.READ_DATA_CRLF;
                }
                case READ_DATA_CRLF -> {
                    consumeCrlf();
                    chunkState = ChunkState.READ_SIZE;
                }
                case DONE -> {
                    return -1;
                }
            }
        }
    }

    private int decodeBytes(byte[] b, int off, int len) throws IOException {
        if (chunkState == ChunkState.DONE) return -1;
        if (len == 0) return 0;

        while (true) {
            switch (chunkState) {
                case READ_SIZE -> readChunkSize();
                case READ_DATA -> {
                    return readChunkData(b, off, len);
                }
                case READ_DATA_CRLF -> {
                    consumeCrlf();
                    chunkState = ChunkState.READ_SIZE;
                }
                case DONE -> {
                    return -1;
                }
            }
        }
    }

    /**
     * Reads up to {@code len} bytes of the current chunk's data, at most what the buffer holds once
     * it is non-empty: bytes already read are returned rather than waiting on the socket for more.
     */
    private int readChunkData(byte[] b, int off, int len) throws IOException {
        int read = 0;
        if (chunkRemaining > 0) {
            if (!ensureData()) throw truncated();
            read = (int) Math.min(Math.min(len, chunkRemaining), buffer.remaining());
            buffer.get(b, off, read);
            chunkRemaining -= read;
        }
        if (chunkRemaining == 0) {
            // A chunk ends here: the next chunk may not have arrived yet, and a
            // streaming reader must see this one now (CHAPPE-010).
            chunkState = ChunkState.READ_DATA_CRLF;
        }
        return read;
    }

    @Override
    int availableBytes() {
        if (chunkState == ChunkState.READ_DATA && chunkRemaining > 0) {
            return (int) Math.min(buffer.remaining(), chunkRemaining);
        }
        return 0;
    }

    /**
     * Reads a chunk-size line, its extensions checked against their grammar and ignored, up to its CRLF, then moves
     * on to the chunk's data, or to the trailer section after the last chunk. A bare CR or LF fails the line
     * (BUG-20261205-85).
     */
    private void readChunkSize() throws IOException {
        var line = new ChunkSizeLine();
        int lineLength = 0;
        beginFraming();
        while (true) {
            int b = nextFramingByteOrFail();
            lineLength = countLineByte(lineLength);
            if (b == '\r') break;
            if (b == '\n') throw lineNotEndedByCrlf();
            line.accept(b);
        }
        expectLf(lineLength);
        long size = line.size();
        chunkRemaining = size;
        if (size == 0) {
            // Last chunk: the trailer section and its final CRLF follow
            consumeTrailers();
            chunkState = ChunkState.DONE;
        } else {
            countChunk(size);
            chunkState = ChunkState.READ_DATA;
        }
    }

    /**
     * Counts a chunk's data against {@code maxBodySize} as soon as its size line is read: a chunk that
     * would take the body past the cap fails before any of its data is read (CHAPPE-020). The stream is
     * then {@link #failed()}, so the connection closes instead of draining it.
     */
    private void countChunk(long size) throws IOException {
        if (size > maxBodySize - wireBytes) throw new RequestBodyTooLargeException(maxBodySize);
        wireBytes += size;
        checkDrainLimit();
    }

    /**
     * Takes one framing byte (size line, extension, CRLF, trailer section) from the buffer, which the
     * caller made non-empty, and counts it against {@code maxBodySize} (CHAPPE-020).
     */
    private int nextFramingByte() throws IOException {
        int b = buffer.get() & 0xFF;
        if (++wireBytes > maxBodySize) throw new RequestBodyTooLargeException(maxBodySize);
        checkDrainLimit();
        return b;
    }

    /** Counts one more byte of the current line against {@link #MAX_CHUNK_LINE_LENGTH}. */
    private static int countLineByte(int lineLength) throws IOException {
        checkLineLength(lineLength);
        return lineLength + 1;
    }

    /** Fails when a line already {@code lineLength} bytes long cannot take one more. */
    private static void checkLineLength(int lineLength) throws IOException {
        if (lineLength >= MAX_CHUNK_LINE_LENGTH) {
            throw new MalformedBodyException("Chunked body line exceeds " + MAX_CHUNK_LINE_LENGTH + " bytes");
        }
    }

    /**
     * Reads the CRLF after a chunk's data. Anything else fails the body: a decoder that took any byte, or a bare LF,
     * for that line end could see another chunk boundary than a front proxy does (BUG-20261205-85).
     */
    private void consumeCrlf() throws IOException {
        beginFraming();
        if (nextFramingByteOrFail() != '\r' || nextFramingByteOrFail() != '\n') {
            throw new MalformedBodyException("Chunk data not followed by CRLF");
        }
    }

    /**
     * Reads the trailer section: field lines ({@code field-name ":" OWS field-value OWS}, RFC 9112 §5), each ended by
     * CRLF, then an empty line. They are parsed, not just skipped, so that {@code Request.trailers()} exposes them, and
     * delivered once the section is whole: a body cut short inside it fails, as it does anywhere else, and so does a
     * line that is not a field line (BUG-20261205-85). The section is bounded as a request head is: at most {@link
     * #maxTrailerSectionSize} bytes and {@link #MAX_TRAILER_FIELDS} fields (BUG-20261205-84).
     */
    private void consumeTrailers() throws IOException {
        StringBuilder line = new StringBuilder();
        int lineLength = 0;
        int sectionBytes = 0;
        int fields = 0;
        Headers.Builder trailers = null;
        beginFraming();
        while (true) {
            int b = nextFramingByteOrFail();
            sectionBytes = countTrailerSectionByte(sectionBytes);
            lineLength = countLineByte(lineLength);
            if (b == '\r') {
                expectLf(lineLength);
                sectionBytes = countTrailerSectionByte(sectionBytes);
                if (line.isEmpty()) break; // the empty line ends the section
                if (++fields > MAX_TRAILER_FIELDS) {
                    throw new MalformedBodyException("Too many trailer fields (max " + MAX_TRAILER_FIELDS + ")");
                }
                trailers = addTrailer(trailers, line);
                line.setLength(0);
                lineLength = 0;
            } else if (b == '\n') {
                throw lineNotEndedByCrlf();
            } else {
                line.append((char) b); // header field bytes, latin-1
            }
        }
        if (trailersConsumer != null && trailers != null) {
            trailersConsumer.accept(trailers.build());
        }
    }

    /** Counts one more byte of the trailer section against {@link #maxTrailerSectionSize} (BUG-20261205-84). */
    private int countTrailerSectionByte(int sectionBytes) throws MalformedBodyException {
        if (sectionBytes >= maxTrailerSectionSize) {
            throw new MalformedBodyException("Trailer section exceeds " + maxTrailerSectionSize + " bytes");
        }
        return sectionBytes + 1;
    }

    /** Reads the LF that must follow the CR ending a line {@code lineLength} bytes long, the CR included. */
    private void expectLf(int lineLength) throws IOException {
        int b = nextFramingByteOrFail();
        checkLineLength(lineLength);
        if (b != '\n') throw lineNotEndedByCrlf();
    }

    /** The next byte of the current framing element; the body fails when the stream ends first. */
    private int nextFramingByteOrFail() throws IOException {
        if (!ensureFraming()) throw new java.io.EOFException("Unexpected end of chunked stream");
        return nextFramingByte();
    }

    private static IOException lineNotEndedByCrlf() {
        return new MalformedBodyException("Chunked body line not ended by CRLF");
    }

    /**
     * Adds the field {@code line} holds to {@code trailers}, created on the first one, its value without the
     * optional whitespace around it. The line must be {@code token ":" OWS field-value OWS}, with no other control
     * byte than HTAB in the value: no whitespace before the colon or at the start of the line (no obs-fold, RFC 9112
     * §5.2), no line without a colon. A field that {@link #HEADER_SECTION_ONLY only the header section may carry} is
     * dropped, never delivered: nothing can merge it into the headers.
     */
    private static Headers.Builder addTrailer(Headers.Builder trailers, StringBuilder line) throws IOException {
        int colon = 0;
        while (colon < line.length() && ChunkSizeLine.isTchar(line.charAt(colon))) colon++;
        if (colon == 0 || colon == line.length() || line.charAt(colon) != ':') throw invalidTrailer();
        String value = fieldValue(line, colon + 1);
        String name = line.substring(0, colon);
        if (HEADER_SECTION_ONLY.contains(name.toLowerCase(Locale.ROOT))) return trailers;
        Headers.Builder builder = trailers != null ? trailers : Headers.builder();
        builder.add(name, value);
        return builder;
    }

    /** The field value from {@code start} to the end of {@code line}, checked, without the OWS around it. */
    private static String fieldValue(StringBuilder line, int start) throws IOException {
        int from = start;
        int end = line.length();
        for (int i = from; i < end; i++) {
            char c = line.charAt(i);
            if (!ChunkSizeLine.isBws(c) && !ChunkSizeLine.isVisibleOrObsText(c)) throw invalidTrailer();
        }
        while (from < end && ChunkSizeLine.isBws(line.charAt(from))) from++;
        while (end > from && ChunkSizeLine.isBws(line.charAt(end - 1))) end--;
        return line.substring(from, end);
    }

    private static IOException invalidTrailer() {
        return new MalformedBodyException("Invalid trailer field");
    }

    /** The connection ended inside a chunk's data: the body is incomplete (CHAPPE-011). */
    private static java.io.EOFException truncated() {
        return new java.io.EOFException("Unexpected end of chunked stream inside a chunk");
    }

    /** Makes the buffer hold chunk data, read from {@link #channel}; {@code false} at EOF. */
    private boolean ensureData() throws IOException {
        if (buffer.hasRemaining()) return true;
        return ReadBuffers.compactAndRead(buffer, channel) > 0;
    }

    /** Makes the buffer hold a byte of the current framing element, read from {@link #framingSource}; {@code false} at EOF. */
    private boolean ensureFraming() throws IOException {
        if (buffer.hasRemaining()) return true;
        return ReadBuffers.compactAndRead(buffer, framingSource) > 0;
    }
}
