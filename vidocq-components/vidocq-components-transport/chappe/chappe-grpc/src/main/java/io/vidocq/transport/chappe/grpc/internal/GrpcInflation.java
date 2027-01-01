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
import java.util.concurrent.atomic.AtomicLong;

/**
 * The gzip decompressor of one call, and the share of its connection's {@link GrpcInflateBudget} the call holds:
 * the inflated size of the last message it received. The share is given back when the handler asks for the next
 * message ({@link #releaseHeld}), when it completes the call on a stream still open, and when it returns, however it
 * ends ({@link #end}): a call reset by the peer, cancelled by its deadline or refused a message ends its handler
 * too. A message the handler keeps past these points is no longer counted.
 */
final class GrpcInflation implements GrpcFrameReader.Decompressor {

    private final GrpcInflateBudget budget;
    private final int maxMessageSize;
    private final AtomicLong charged = new AtomicLong();
    /** The bytes of a request body read whole, charged until the call ends (gRPC-Web text mode). */
    private final AtomicLong bodyCharged = new AtomicLong();

    private volatile boolean ended;

    GrpcInflation(GrpcInflateBudget budget, int maxMessageSize) {
        this.budget = budget;
        this.maxMessageSize = maxMessageSize;
    }

    @Override
    public byte[] decompress(byte[] compressed) throws IOException {
        byte[] message = budget.inflate(compressed, maxMessageSize);
        charged.addAndGet(message.length);
        // A read on a thread the handler left behind: the message is charged only while it is inflated.
        if (ended) releaseHeld();
        return message;
    }

    /** The budget of the connection the call draws on. */
    GrpcInflateBudget budget() {
        return budget;
    }

    /**
     * Charges {@code bytes} of the request body to the budgets, until the call {@linkplain #end ends}.
     *
     * @throws GrpcMessageTooLargeException if they do not fit
     */
    void chargeBody(long bytes) throws GrpcMessageTooLargeException {
        budget.reserveReceived(bytes);
        bodyCharged.addAndGet(bytes);
    }

    /** The handler asks for its next message: the one before is no longer charged. */
    void releaseHeld() {
        budget.release(charged.getAndSet(0));
    }

    /** The handler returned: the call holds nothing any more. */
    void end() {
        ended = true;
        releaseHeld();
        budget.release(bodyCharged.getAndSet(0));
    }
}
