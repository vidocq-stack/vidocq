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
package io.vidocq.transport.chappe.grpc.internal;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

/**
 * A {@link GZIPInputStream} over a peer's message, with a bound on empty members.
 * <p>
 * A gzip stream may hold several members (RFC 1952 §2.2), which the JDK reads. At the end of a
 * member it calls {@code read} again from within {@code read} to start the next one, so each
 * consecutive empty member adds a level of recursion, and a few hundred thousand of them, 20 bytes
 * each, exhaust the stack. This class counts the nested calls and refuses the message past
 * {@value #MAX_NESTED_READS}. Members that hold data do not accumulate: each read returns with them.
 */
final class GzipMessageInputStream extends GZIPInputStream {

    static final int MAX_NESTED_READS = 64;

    private int nestedReads;

    GzipMessageInputStream(InputStream in) throws IOException {
        super(in);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (nestedReads == MAX_NESTED_READS) {
            throw new GrpcFrameException("gRPC message holds too many consecutive empty gzip members");
        }
        nestedReads++;
        try {
            return super.read(buffer, offset, length);
        } finally {
            nestedReads--;
        }
    }
}
