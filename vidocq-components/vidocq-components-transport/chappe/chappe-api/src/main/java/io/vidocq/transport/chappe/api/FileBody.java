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

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.concurrent.Flow;

/**
 * A body backed by a file: by its path, which is opened when the body is read ({@link Body#ofFile(Path)}), or by a
 * file already opened ({@link OpenFile#body()}), which is read through the descriptor it holds and closed when the
 * body is released.
 */
public final class FileBody implements Body {
    private final Path path;
    private final long offset;
    private final long length;

    /** The file this body reads, opened before the body was built; {@code null} when the body opens its path. */
    private final OpenFile file;

    FileBody(Path path, long offset, long length) {
        this.file = null;
        this.path = path;
        this.offset = offset;
        try {
            this.length = length >= 0 ? length : Files.size(path) - offset;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    FileBody(OpenFile file, long offset, long length) {
        this.file = file;
        this.path = file.path();
        this.offset = offset;
        this.length = length;
    }

    @Override
    public long contentLength() {
        return length;
    }

    public Path path() {
        return path;
    }

    public long offset() {
        return offset;
    }

    /**
     * The descriptor of the file this body reads, when the file was opened before the body was built; {@code null}
     * when the body opens its {@link #path()} itself. It belongs to the body: the reader must not close it, and reads
     * it by position ({@code transferTo(position, …)}, {@code read(buffer, position)}), as others may read it too.
     */
    public FileChannel heldChannel() {
        return file == null ? null : file.channel();
    }

    /** Closes the file this body holds open, once; nothing for a body that opens its path when it is read. */
    @Override
    public void release() {
        if (file != null) file.close();
    }

    @Override
    public InputStream asInputStream() {
        if (file != null) return file.stream(offset, length, true);
        try {
            var fis = new FileInputStream(path.toFile());
            if (offset > 0) fis.skipNBytes(offset); // skipNBytes garantit le skip complet, contrairement à skip()
            return fis;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Flow.Publisher<ByteBuffer> asPublisher() {
        return Body.of(asInputStream(), length).asPublisher();
    }
}
