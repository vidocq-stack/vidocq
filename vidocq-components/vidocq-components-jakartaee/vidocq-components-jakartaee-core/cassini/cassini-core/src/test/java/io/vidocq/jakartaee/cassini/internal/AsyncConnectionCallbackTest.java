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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ConnectionCallback;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A {@link ConnectionCallback} registered after the client disconnected runs right away, once, with the
 * {@link AsyncResponse} it was registered on; one registered before runs once, when the disconnect is seen
 * (BUG-20261128-05).
 */
class AsyncConnectionCallbackTest {

    static final List<AsyncResponse> LATE_CLASS_CALLS = new CopyOnWriteArrayList<>();

    /** Instantiated by {@code register(Class)}. */
    public static final class RecordingCallback implements ConnectionCallback {
        @Override
        public void onDisconnect(AsyncResponse disconnected) {
            LATE_CLASS_CALLS.add(disconnected);
        }
    }

    @Test
    void aCallbackRegisteredBeforeTheDisconnectRunsOnce() {
        var response = new CassiniAsyncResponseImpl();
        var calls = new CopyOnWriteArrayList<AsyncResponse>();
        response.register((ConnectionCallback) calls::add);

        response.fireDisconnect();
        response.fireDisconnect();

        assertEquals(1, calls.size());
        assertSame(response, calls.getFirst());
    }

    @Test
    void anInstanceRegisteredAfterTheDisconnectRunsAtRegistration() {
        var response = new CassiniAsyncResponseImpl();
        response.fireDisconnect();
        var calls = new CopyOnWriteArrayList<AsyncResponse>();

        var recognized = response.register((ConnectionCallback) calls::add);

        assertEquals(List.of(ConnectionCallback.class), List.copyOf(recognized));
        assertEquals(1, calls.size());
        assertSame(response, calls.getFirst());
        response.fireDisconnect();
        assertEquals(1, calls.size(), "a late callback runs once, not again on a later disconnect notice");
    }

    @Test
    void aClassRegisteredAfterTheDisconnectRunsAtRegistration() {
        LATE_CLASS_CALLS.clear();
        var response = new CassiniAsyncResponseImpl();
        response.fireDisconnect();

        response.register(RecordingCallback.class, RecordingCallback.class);

        assertEquals(List.of(response, response), List.copyOf(LATE_CLASS_CALLS));
    }

    @Test
    void theInstanceFormsWithSeveralCallbacksRunTheLateOnes() {
        var response = new CassiniAsyncResponseImpl();
        response.fireDisconnect();
        var calls = new AtomicInteger();

        response.register((ConnectionCallback) _ -> calls.incrementAndGet(),
                (ConnectionCallback) _ -> calls.incrementAndGet());

        assertEquals(2, calls.get());
    }

    @RepeatedTest(50)
    void aRegistrationRacingTheDisconnectRunsExactlyOnce() throws Exception {
        var response = new CassiniAsyncResponseImpl();
        int callbacks = 16;
        var counts = new ArrayList<AtomicInteger>();
        var tasks = new ArrayList<Future<?>>();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callbacks; i++) {
                var count = new AtomicInteger();
                counts.add(count);
                tasks.add(executor.submit(() -> {
                    start.await();
                    return response.register((ConnectionCallback) _ -> count.incrementAndGet());
                }));
            }
            tasks.add(executor.submit(() -> {
                start.await();
                response.fireDisconnect();
                return null;
            }));
            start.countDown();
            for (var task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        }
        for (var count : counts) {
            assertEquals(1, count.get(), "every callback runs exactly once, whichever side won the race");
        }
    }
}
