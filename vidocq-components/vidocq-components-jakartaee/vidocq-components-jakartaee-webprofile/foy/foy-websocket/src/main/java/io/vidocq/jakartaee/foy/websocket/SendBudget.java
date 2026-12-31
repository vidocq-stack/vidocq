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
package io.vidocq.jakartaee.foy.websocket;

import java.util.Comparator;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The bytes that the asynchronous sends of all the sessions of a container hold while they wait
 * ({@link SessionLimits#maxTotalQueuedBytes()}, BUG-20261219-48). The bound of each session alone lets many sessions
 * whose peers do not read hold the heap together; this one bounds them all. When a send takes the waiting bytes
 * beyond it, the session that holds the most gives them back: another one closes when it holds more than the sender,
 * the sender's own session otherwise.
 */
final class SendBudget {

    private final long maxBytes;
    private final Supplier<Stream<AsyncRemote>> holders;
    private final AtomicLong bytes = new AtomicLong();

    /**
     * @param maxBytes the most bytes the waiting sends hold together; {@code 0} or less for no limit
     * @param holders  the asynchronous remotes of the open sessions, those that may hold bytes
     */
    SendBudget(long maxBytes, Supplier<Stream<AsyncRemote>> holders) {
        this.maxBytes = maxBytes;
        this.holders = holders;
    }

    /** A send of {@code weight} bytes waits. */
    void take(long weight) {
        bytes.addAndGet(weight);
    }

    /** A send of {@code weight} bytes no longer waits. */
    void giveBack(long weight) {
        bytes.addAndGet(-weight);
    }

    /**
     * Whether the waiting bytes are within the bound, once the remotes that hold more than {@code sender} were shed
     * one by one, the heaviest first, while they were beyond it.
     */
    boolean holds(AsyncRemote sender) {
        if (maxBytes <= 0) {
            return true;
        }
        while (bytes.get() > maxBytes) {
            AsyncRemote heaviest = holders.get()
                    .filter(remote -> !sender.equals(remote))
                    .max(Comparator.comparingLong(AsyncRemote::queuedBytes))
                    .orElse(null);
            if (heaviest == null || heaviest.queuedBytes() <= sender.queuedBytes()) {
                return false;
            }
            heaviest.shed();
        }
        return true;
    }
}
