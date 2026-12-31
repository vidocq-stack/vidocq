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

import io.vidocq.jakartaee.foy.websocket.SendTurn.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** No message lands between the parts of another one. */
@Timeout(value = 30, unit = SECONDS)
class SendTurnTest {

    private static final Set<Thread.State> WAITS = Set.of(Thread.State.WAITING, Thread.State.TIMED_WAITING);

    private final AtomicBoolean open = new AtomicBoolean(true);
    private final AtomicInteger expired = new AtomicInteger();
    private final SendTurn turn = new SendTurn(open::get, Duration.ofHours(1), expired::incrementAndGet);
    private final List<String> written = new CopyOnWriteArrayList<>();

    @Test
    void aMessageOfAnotherThreadWaitsForTheLastPart() throws Exception {
        send(Message.TEXT, false, "one");
        var other = waiting(Message.WHOLE);
        var binary = waiting(Message.BINARY);

        send(Message.TEXT, false, "two");
        send(Message.TEXT, true, "three");

        other.result.get(10, SECONDS);
        binary.result.get(10, SECONDS);
        assertEquals(List.of("one", "two", "three"), written.subList(0, 3));
        assertEquals(5, written.size());
    }

    @Test
    void itIsRefusedAlsoWhenAnotherPartWaits() throws Exception {
        send(Message.TEXT, false, "one");
        var binary = waiting(Message.BINARY);

        assertThrows(IllegalStateException.class, () -> send(Message.WHOLE, true, "whole"));
        send(Message.TEXT, true, "two");

        binary.result.get(10, SECONDS);
        assertEquals(List.of("one", "two", "BINARY"), written);
    }

    @Test
    void anotherThreadMaySendTheNextPart() throws Exception {
        send(Message.TEXT, false, "one");

        var next = new Sender(Message.TEXT);
        next.result.get(10, SECONDS);
        send(Message.TEXT, true, "three");
        send(Message.WHOLE, true, "whole");

        assertEquals(List.of("one", "TEXT", "three", "whole"), written);
    }

    /** It would wait for a last part it cannot send. */
    @Test
    void aThreadInsideItsOwnMessageIsRefused() throws Exception {
        send(Message.TEXT, false, "one");

        assertThrows(IllegalStateException.class, () -> send(Message.WHOLE, true, "whole"));
        assertThrows(IllegalStateException.class, () -> send(Message.BINARY, true, "binary"));
        send(Message.TEXT, true, "two");
        send(Message.WHOLE, true, "whole");

        assertEquals(List.of("one", "two", "whole"), written);
    }

    /** The transport orders them, and tells each why it failed. */
    @Test
    void messagesInOnePieceDoNotWaitForEachOther() throws Exception {
        turn.run(Message.WHOLE, true, () -> {
            var other = new Sender(Message.WHOLE);
            assertDoesNotThrow(() -> other.result.get(10, SECONDS));
        });

        assertEquals(List.of("WHOLE"), written);
    }

    /** Else a peer that many threads write to would keep a message in parts out for ever. */
    @Test
    void aPartThatWaitsGoesBeforeTheMessagesThatComeAfterIt() throws Exception {
        var release = new CountDownLatch(1);
        var first = Thread.ofVirtual().start(() -> assertDoesNotThrow(() -> turn.run(Message.WHOLE, true, () -> {
            written.add("first");
            assertTrue(assertDoesNotThrow(() -> release.await(10, SECONDS)));
        })));
        while (written.isEmpty()) {
            Thread.onSpinWait();
        }
        var part = waiting(Message.BINARY);
        var late = waiting(Message.WHOLE);

        release.countDown();
        part.result.get(10, SECONDS);
        first.join();
        late.result.get(10, SECONDS);

        assertEquals(List.of("first", "BINARY", "WHOLE"), written);
    }

    @Test
    void aFirstPartThatFailsLeavesNoMessageToWaitFor() throws Exception {
        assertThrows(IOException.class, () -> turn.run(Message.TEXT, false, () -> {
            throw new IOException("Broken pipe");
        }));

        send(Message.BINARY, true, "binary");

        assertEquals(List.of("binary"), written);
    }

    /** The peer still waits for the rest of the message: nothing else goes out before its last part. */
    @Test
    void aLaterPartThatFailsLeavesTheMessageOpen() throws Exception {
        send(Message.TEXT, false, "one");
        assertThrows(InterruptedIOException.class, () -> turn.run(Message.TEXT, true, () -> {
            throw new InterruptedIOException("Interrupted before it wrote anything");
        }));

        assertThrows(IllegalStateException.class, () -> send(Message.WHOLE, true, "whole"));
        send(Message.TEXT, true, "two");
        send(Message.WHOLE, true, "whole");

        assertEquals(List.of("one", "two", "whole"), written);
    }

    @Test
    void theEndOfTheSessionFailsWhatWaits() throws Exception {
        send(Message.TEXT, false, "one");
        var other = waiting(Message.WHOLE);

        turn.end();

        assertInstanceOf(IOException.class, other.failure());
        assertThrows(IOException.class, () -> send(Message.TEXT, true, "late"));
        assertEquals(List.of("one"), written);
    }

    /** A cut connection has no last part, and the thread that waits may be the one that would report the cut. */
    @Test
    void aCutConnectionFailsWhatWaits() throws Exception {
        send(Message.TEXT, false, "one");
        var whole = waiting(Message.WHOLE);
        var binary = waiting(Message.BINARY);

        open.set(false);

        assertInstanceOf(IOException.class, whole.failure());
        assertInstanceOf(IOException.class, binary.failure());
        assertEquals(0, expired.get());
    }

    @Test
    void aLastPartThatNeverComesClosesTheSession() throws Exception {
        var hurried = new SendTurn(open::get, Duration.ofMillis(1), expired::incrementAndGet);
        Thread.ofVirtual().start(() -> assertDoesNotThrow(() -> hurried.run(Message.TEXT, false, () -> { }))).join();

        assertThrows(SocketTimeoutException.class, () -> hurried.run(Message.WHOLE, true, () -> { }));
        assertEquals(1, expired.get());
    }

    @Test
    void anInterruptEndsTheWait() throws Exception {
        send(Message.TEXT, false, "one");
        var other = waiting(Message.WHOLE);

        other.thread.interrupt();

        assertInstanceOf(InterruptedIOException.class, other.failure());
        assertTrue(other.interrupted.get(10, SECONDS), "the interrupt stays set");
    }

    private void send(Message message, boolean last, String what) throws IOException {
        turn.run(message, last, () -> written.add(what));
    }

    /** A sender on a thread of its own, once it waits for its turn. */
    private Sender waiting(Message message) throws InterruptedException {
        var sender = new Sender(message);
        sender.started.await();
        while (!WAITS.contains(sender.thread.getState())) {
            Thread.onSpinWait();
        }
        return sender;
    }

    private final class Sender {
        final CountDownLatch started = new CountDownLatch(1);
        final CompletableFuture<Void> result = new CompletableFuture<>();
        final CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        final Thread thread;

        Sender(Message message) {
            thread = Thread.ofVirtual().start(() -> {
                started.countDown();
                try {
                    send(message, message != Message.TEXT, message.name());
                    result.complete(null);
                } catch (IOException e) {
                    interrupted.complete(Thread.currentThread().isInterrupted());
                    result.completeExceptionally(e);
                }
            });
        }

        Throwable failure() {
            return assertThrows(java.util.concurrent.ExecutionException.class, () -> result.get(10, SECONDS))
                    .getCause();
        }
    }
}
