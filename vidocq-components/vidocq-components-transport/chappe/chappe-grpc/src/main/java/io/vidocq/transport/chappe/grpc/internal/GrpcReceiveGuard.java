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
import java.time.Duration;

import io.vidocq.transport.chappe.http.h2.Http2Stream;

/**
 * What surrounds the read of the payload of each message of a gRPC call over HTTP/2 (BUG-20270101-103): the bytes the
 * message is about to hold are charged to the budget of the connection and of the server, for the share of the
 * client address ({@link GrpcInflateBudget#reserveReceived}), and the reads that wait for them may wait {@code
 * readTimeout} in all while the message brings fewer than 1 KiB ({@link Http2Stream#boundMessageRead}). Between two
 * messages, a call waits under {@code streamIdleTimeout} alone, as it did.
 */
final class GrpcReceiveGuard implements GrpcFrameReader.PayloadGuard {

    private final GrpcInflateBudget budget;
    private final Http2Stream stream;
    private final Duration readTimeout;

    /**
     * @param readTimeout the bound on the wait for a message once its prefix arrived; {@code null}, zero or negative
     *     for none
     */
    GrpcReceiveGuard(GrpcInflateBudget budget, Http2Stream stream, Duration readTimeout) {
        this.budget = budget;
        this.stream = stream;
        this.readTimeout = readTimeout == null || readTimeout.isZero() || readTimeout.isNegative() ? null : readTimeout;
    }

    @Override
    public void begin(long length) throws IOException {
        budget.reserveReceived(length);
        stream.boundMessageRead(readTimeout);
    }

    @Override
    public void end(long length) {
        stream.boundMessageRead(null);
        budget.release(length);
    }
}
