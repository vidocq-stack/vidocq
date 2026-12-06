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
package io.vidocq.chappe.http.h2;

import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;

/** Channels for the frame-loop tests: a peer that sends exact bytes and then ends. */
final class FrameChannels {

    private FrameChannels() {}

    /** A channel that serves {@code bytes} and then ends: a peer that sends exactly that and closes. */
    static ReadableByteChannel finite(byte[] bytes) {
        return new ReadableByteChannel() {
            private int served;

            @Override
            public int read(ByteBuffer dst) {
                if (served >= bytes.length) return -1;
                int n = 0;
                while (dst.hasRemaining() && served < bytes.length) {
                    dst.put(bytes[served++]);
                    n++;
                }
                return n;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // Nothing to release: the channel serves bytes from memory.
            }
        };
    }
}
