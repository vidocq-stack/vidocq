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
package io.vidocq.jakartaee.huygens.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.Trigger;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The races and the shutdown of the managed scheduled executor service of
 * {@link Huygens}: a shutdown or a cancellation landing while a run is ending
 * must not let a new run start nor notify a submission after the done of the
 * series, the run and the cancellation each fire their done once, and a schedule
 * racing a shutdown is either rejected or cancelled, never left pending. Each
 * scenario is repeated with latches, without sleeping.
 */
class ManagedScheduledShutdownTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final int ITERATIONS = 100;

    @Test
    @Timeout(120)
    void shutdownWhilePeriodicRunIsEndingThenNoRunStarts() throws Exception {
        for (int i = 0; i < ITERATIONS; i++) {
            ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("shutdown-ending-" + i,
                    ExecutorSettings.defaults(), null);
            ManagedScheduledListenerTest.RecordingListener listener = new ManagedScheduledListenerTest.RecordingListener();
            AtomicInteger runs = new AtomicInteger();
            AtomicReference<Thread> runThread = new AtomicReference<>();
            CountDownLatch runStarted = new CountDownLatch(1);
            CountDownLatch releaseRun = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        if (runs.incrementAndGet() > 1) {
                            return;
                        }
                        runThread.compareAndSet(null, Thread.currentThread());
                        runStarted.countDown();
                        awaitQuietly(releaseRun);
                    }, listener), 0, 10, TimeUnit.MILLISECONDS);
            try {
                assertTrue(runStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first run did not start");
                Huygens.shutdown(executor);
                assertTrue(future.isCancelled(), "the periodic future was not cancelled by the shutdown");
                releaseRun.countDown();
                awaitRunEnd(runThread);
                // The run ended: the series did not re-arm, and the shutdown cancelled it
                // with taskAborted and a single taskDone.
                assertEquals(1, runs.get(), "more than one run: " + runs.get());
                assertEquals(List.of("submitted", "starting", "aborted:CancellationException",
                        "done:CancellationException"), listener.events);
            } finally {
                releaseRun.countDown();
                Huygens.shutdown(executor);
            }
        }
    }

    @Test
    @Timeout(120)
    void cancelAgainstTheEndOfARun() throws Exception {
        for (int i = 0; i < ITERATIONS; i++) {
            ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("cancel-ending-" + i,
                    ExecutorSettings.defaults(), null);
            BlockingDoneListener listener = new BlockingDoneListener();
            AtomicInteger runs = new AtomicInteger();
            AtomicReference<Thread> runThread = new AtomicReference<>();
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        runs.incrementAndGet();
                        runThread.compareAndSet(null, Thread.currentThread());
                    }, listener), 0, 10, TimeUnit.MILLISECONDS);
            try {
                // The first run is ending inside the listener's taskDone.
                assertTrue(listener.firstDoneEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the first run did not reach its taskDone");
                assertTrue(future.cancel(false), "the cancellation was refused");
                assertTrue(future.isCancelled());
                listener.releaseFirstDone.countDown();
                awaitRunEnd(runThread);
                // The run fired its taskDone once, and the cancellation fired
                // taskAborted then taskDone: no submission is notified after the done.
                assertEquals(List.of("submitted", "starting", "done:null", "aborted:CancellationException",
                        "done:CancellationException"), listener.events);
                assertNoSubmissionAfterLastDone(listener.events);
                assertEquals(1, runs.get(), "more than one run: " + runs.get());
            } finally {
                listener.releaseFirstDone.countDown();
                Huygens.shutdown(executor);
            }
        }
    }

    @Test
    @Timeout(120)
    void shutdownAgainstConcurrentSchedule() throws Exception {
        for (int i = 0; i < ITERATIONS; i++) {
            ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("shutdown-schedule-" + i,
                    ExecutorSettings.defaults(), null);
            CountDownLatch go = new CountDownLatch(1);
            AtomicReference<ScheduledFuture<?>> scheduled = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread scheduler = new Thread(() -> {
                awaitQuietly(go);
                try {
                    // A long delay: the task stays pending unless the shutdown cancels it.
                    scheduled.set(executor.schedule(() -> {
                    }, 1, TimeUnit.HOURS));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            scheduler.start();
            go.countDown();
            Huygens.shutdown(executor);
            scheduler.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertFalse(scheduler.isAlive(), "the scheduler thread is stuck");
            if (failure.get() != null) {
                assertInstanceOf(RejectedExecutionException.class, failure.get(),
                        "unexpected failure: " + failure.get());
            } else {
                ScheduledFuture<?> future = scheduled.get();
                assertNotNull(future);
                assertTrue(future.isCancelled(), "the schedule returned a pending future after the shutdown");
            }
        }
    }

    @Test
    @Timeout(120)
    void cancelWhileTheTriggerComputesTheNextRunNotifiesNoSubmissionAfterDone() throws Exception {
        for (int i = 0; i < ITERATIONS; i++) {
            ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("cancel-trigger-" + i,
                    ExecutorSettings.defaults(), null);
            ManagedScheduledListenerTest.RecordingListener listener = new ManagedScheduledListenerTest.RecordingListener();
            BlockingTrigger trigger = new BlockingTrigger();
            AtomicReference<Thread> runThread = new AtomicReference<>();
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        runThread.compareAndSet(null, Thread.currentThread());
                    }, listener), trigger);
            try {
                // The first run happens, then the trigger computes the next run time and blocks.
                assertTrue(trigger.nextRunEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the trigger did not compute the next run time");
                assertTrue(future.cancel(false), "the cancellation was refused");
                assertTrue(future.isCancelled());
                trigger.releaseNextRun.countDown();
                awaitRunEnd(runThread);
                // The trigger answered: the series is cancelled, no submission after the done.
                assertNoSubmissionAfterLastDone(listener.events);
            } finally {
                trigger.releaseNextRun.countDown();
                Huygens.shutdown(executor);
            }
        }
    }

    /** Asserts that no {@code submitted} event is recorded after the last {@code done:} event. */
    private static void assertNoSubmissionAfterLastDone(List<String> events) {
        int lastDone = -1;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).startsWith("done:")) {
                lastDone = i;
            }
        }
        assertTrue(lastDone >= 0, "no taskDone event: " + events);
        for (int i = lastDone + 1; i < events.size(); i++) {
            assertNotEquals("submitted", events.get(i), "a submission was notified after the done: " + events);
        }
    }

    /** Waits for the thread that ran the task to end, so the events are final. */
    private static void awaitRunEnd(AtomicReference<Thread> runThread) throws InterruptedException {
        Thread thread = runThread.get();
        assertNotNull(thread, "the run thread was not recorded");
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertFalse(thread.isAlive(), "the run thread is stuck");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** A listener that blocks the first {@code taskDone}, so a cancellation can land while a run is ending. */
    private static final class BlockingDoneListener implements ManagedTaskListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch firstDoneEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirstDone = new CountDownLatch(1);
        private final AtomicInteger doneCalls = new AtomicInteger();

        @Override
        public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
            events.add("submitted");
        }

        @Override
        public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
            events.add("starting");
        }

        @Override
        public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task, Throwable exception) {
            events.add("aborted:" + exception.getClass().getSimpleName());
        }

        @Override
        public void taskDone(Future<?> future, ManagedExecutorService executor, Object task, Throwable exception) {
            events.add("done:" + (exception == null ? "null" : exception.getClass().getSimpleName()));
            if (doneCalls.incrementAndGet() == 1) {
                firstDoneEntered.countDown();
                awaitQuietly(releaseFirstDone);
            }
        }
    }

    /** A trigger that blocks the computation of the next run time after the first run. */
    private static final class BlockingTrigger implements Trigger {
        final CountDownLatch nextRunEntered = new CountDownLatch(1);
        final CountDownLatch releaseNextRun = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            if (calls.incrementAndGet() == 1) {
                return new Date(System.currentTimeMillis() + 50);
            }
            nextRunEntered.countDown();
            awaitQuietly(releaseNextRun);
            return new Date(System.currentTimeMillis() + 50);
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return false;
        }
    }
}
