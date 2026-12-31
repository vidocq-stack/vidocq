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
package io.vidocq.transport.chappe.fuzz;

import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;

/** The bytes of a fuzz input, handed over at most {@code chunk} at a time, as a socket may, then the end of stream. */
public final class FragmentedChannel implements ReadableByteChannel {

    private final ByteBuffer source;
    private final int chunk;

    public FragmentedChannel(byte[] bytes, int chunk) {
        this.source = ByteBuffer.wrap(bytes);
        this.chunk = chunk;
    }

    /** A size of read picked by a byte of the input: a power of two from 1 to 32 KiB. */
    public static int chunkSize(byte pick) {
        return 1 << (pick & 0x0F);
    }

    @Override
    public int read(ByteBuffer dst) {
        if (!source.hasRemaining()) {
            return -1;
        }
        int n = Math.min(Math.min(chunk, source.remaining()), dst.remaining());
        dst.put(source.slice(source.position(), n));
        source.position(source.position() + n);
        return n;
    }

    @Override
    public boolean isOpen() {
        return true;
    }

    @Override
    public void close() {
        // nothing to release
    }
}
