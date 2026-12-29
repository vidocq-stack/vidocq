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
package io.vidocq.foy.websocket;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Whose turn it is to send a message of a session. RFC 6455 section 5.4 lets no other message between the parts of
 * one: a message of another thread waits for the last part, and one of the thread that sends the parts, which would
 * wait for itself, is refused. Messages in one piece do not wait for each other here: the transport orders them. Pings
 * and pongs take no turn.
 *
 * <p>The next part may come from another thread: a part of the same kind always continues the message.
 */
final class SendTurn {

    /** What is sent. */
    enum Message {
        /** A text message in parts. */
        TEXT,
        /** A binary message in parts. */
        BINARY,
        /** A message in one piece. */
        WHOLE
    }

    /** A write of the transport. */
    @FunctionalInterface
    interface Write {
        void run() throws IOException;
    }

    /** Never held while the transport writes. */
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition freed = lock.newCondition();
    /** The messages in one piece being written. */
    private int wholes;
    /** The parts that wait: no message in one piece goes before them, or many of them would keep a part out. */
    private int waitingParts;
    private boolean writingPart;
    /** The message whose last part has not been sent, {@code null} for none, and the thread of its latest part. */
    private Message started;
    private Thread sender;
    private boolean ended;

    /**
     * Runs {@code write} once it is the turn of {@code message}.
     *
     * @param last whether the message ends with this write
     * @throws IOException           when the session ends first, when the thread is interrupted, or the write's own
     * @throws IllegalStateException when this thread has not sent the last part of another message
     */
    void run(Message message, boolean last, Write write) throws IOException {
        take(message);
        boolean written = false;
        try {
            write.run();
            written = true;
        } finally {
            // A write that failed leaves no message to go on with.
            give(message, written && !last);
        }
    }

    /** The session ended: what waits, and what comes later, fails. */
    void end() {
        lock.lock();
        try {
            ended = true;
            freed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void take(Message message) throws IOException {
        lock.lock();
        try {
            if (message == Message.WHOLE) {
                while (!ended && (isInside(message) || waitingParts > 0)) {
                    freed.await();
                }
            } else {
                awaitPart(message);
            }
            if (ended) {
                throw new IOException("The WebSocket session is not open");
            }
            if (message == Message.WHOLE) {
                wholes++;
            } else {
                writingPart = true;
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while another message was being sent");
        } finally {
            lock.unlock();
        }
    }

    private void awaitPart(Message message) throws InterruptedException {
        waitingParts++;
        try {
            while (!ended && (wholes > 0 || isInside(message))) {
                freed.await();
            }
        } finally {
            waitingParts--;
            freed.signalAll();
        }
    }

    /** Whether {@code message} would land inside another one, or beside a part being written. */
    private boolean isInside(Message message) {
        if (started == null || started == message) {
            return writingPart;
        }
        if (Thread.currentThread().equals(sender)) {
            throw new IllegalStateException("The message this thread sends in parts has not ended");
        }
        return true;
    }

    private void give(Message message, boolean unfinished) {
        lock.lock();
        try {
            if (message == Message.WHOLE) {
                wholes--;
            } else {
                writingPart = false;
                started = unfinished ? message : null;
                sender = unfinished ? Thread.currentThread() : null;
            }
            freed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
