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
package io.vidocq.transport.chappe.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A file opened once, and served from that descriptor: the size, the bytes a cache or a tag reads and the body sent to
 * the client all come from the file that was opened, never from a name looked up again. A file replaced by a link
 * between the check of its path and the write of its response is then the file that was checked, not the one the link
 * names.
 * <p>
 * It is opened on a path that holds no link already (the caller resolved it, and checked that it lies where it may),
 * without following a link at its last segment, and it holds a place of an {@link OpenFiles} from the moment it is
 * opened until it is closed: by {@link #close()}, by {@link Body#release()} of its {@link #body()}, or when the stream
 * the body gave is closed.
 */
public final class OpenFile implements AutoCloseable {

    private final Path path;
    private final FileChannel channel;
    private final OpenFiles.Permit place;
    private final long size;
    private final AtomicBoolean closed = new AtomicBoolean();

    private OpenFile(Path path, FileChannel channel, OpenFiles.Permit place, long size) {
        this.path = path;
        this.channel = channel;
        this.place = place;
        this.size = size;
    }

    /**
     * Opens {@code path} for reading, without following a link at its last segment, and counts it in {@code files}.
     *
     * @param path the path of the file, with no link in it: its real path
     * @param files the count the file takes a place in
     * @throws OpenFiles.ExhaustedException when no place of {@code files} is free: nothing is opened
     * @throws IOException when the file cannot be opened, or is a link
     */
    public static OpenFile open(Path path, OpenFiles files) throws IOException {
        Objects.requireNonNull(path, "path");
        OpenFiles.Permit place = files.tryAcquire();
        if (place == null) throw new OpenFiles.ExhaustedException();
        FileChannel opened = null;
        try {
            opened = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            return new OpenFile(path, opened, place, opened.size());
        } catch (IOException | RuntimeException e) {
            if (opened != null) closeQuietly(opened);
            place.close();
            throw e;
        }
    }

    /** The path the file was opened on. */
    public Path path() {
        return path;
    }

    /** The size of the file when it was opened, in bytes. */
    public long size() {
        return size;
    }

    /**
     * A stream of the file from its start, which reads the descriptor this file holds at its own position: several
     * streams, and a transfer, may read it at once. Closing the stream does not close the file.
     */
    public InputStream inputStream() {
        return new PositionalStream(this, 0, size, false);
    }

    /**
     * The body that sends the whole file. It owns the file from now on: its {@link Body#release() release}, and the
     * close of the stream it gave, close the file.
     */
    public Body body() {
        return new FileBody(this, 0, size);
    }

    /** Closes the descriptor and gives the place back, once. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            closeQuietly(channel);
        } finally {
            place.close();
        }
    }

    /** The descriptor, for the transport that sends the file without copying it. */
    FileChannel channel() {
        return channel;
    }

    InputStream stream(long from, long count, boolean closesFile) {
        return new PositionalStream(this, from, count, closesFile);
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException _) {
            // best-effort: closing a file never fails the exchange
        }
    }

    /** Reads {@code count} bytes of the file from {@code from}, by position: the descriptor's own is never moved. */
    private static final class PositionalStream extends InputStream {
        private final OpenFile file;
        private final boolean closesFile;
        private long position;
        private long remaining;

        PositionalStream(OpenFile file, long from, long count, boolean closesFile) {
            this.file = file;
            this.position = from;
            this.remaining = count;
            this.closesFile = closesFile;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) return 0;
            if (remaining <= 0) return -1;
            int n = file.channel.read(ByteBuffer.wrap(b, off, (int) Math.min(len, remaining)), position);
            if (n < 0) return -1; // the file is shorter than it was: its end
            position += n;
            remaining -= n;
            return n;
        }

        @Override
        public int available() {
            return (int) Math.min(remaining, Integer.MAX_VALUE);
        }

        @Override
        public void close() {
            if (closesFile) file.close();
        }
    }
}
