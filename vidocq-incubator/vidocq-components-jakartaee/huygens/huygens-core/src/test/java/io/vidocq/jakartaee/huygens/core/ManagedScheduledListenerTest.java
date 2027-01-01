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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The lifecycle events of a one-shot task scheduled on the managed scheduled
 * executor service of {@link Huygens}: a task implementing {@link ManagedTask}
 * provides a {@link ManagedTaskListener} that is notified of the submission, the
 * start, the completion and the abortion of the task, exactly as for a task
 * submitted to the managed executor service. A listener that throws changes
 * nothing; a context {@code begin()} that throws completes the future
 * exceptionally and {@code get()} returns.
 */
class ManagedScheduledListenerTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static Path providerDir;
    private static URLClassLoader providerLoader;

    private ClassLoader initialTccl;

    @BeforeAll
    static void installTestProvider() throws Exception {
        providerDir = Files.createTempDirectory("huygens-test-provider");
        TestProviderFixtures.writeProvider(providerDir);
        providerLoader = TestProviderFixtures.providerLoader(providerDir);
    }

    @AfterAll
    static void removeTestProvider() throws Exception {
        providerLoader.close();
        try (var paths = Files.walk(providerDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException _) {
                    // Best-effort cleanup of the temporary directory.
                }
            });
        }
    }

    @BeforeEach
    void saveThreadState() {
        initialTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(providerLoader);
        TestThreadContextProvider.EVENTS.clear();
    }

    @AfterEach
    void restoreThreadState() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        TestThreadContextProvider.VALUE.remove();
    }

    private static ManagedScheduledExecutorService executor() {
        return Huygens.managedScheduledExecutorService("scheduled-listener",
                ExecutorSettings.defaults(), Huygens.contextService(ContextServiceSettings.defaults()));
    }

    @Test
    @Timeout(30)
    void eventsComeInOrderSubmittedStartingDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            ScheduledFuture<String> future = executor.schedule(new TestCallable("result", listener), 50,
                    TimeUnit.MILLISECONDS);
            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "starting", "done:null"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void eventsComeInOrderForAFailure() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            IllegalStateException cause = new IllegalStateException("boom");
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
                throw cause;
            }, listener), 50, TimeUnit.MILLISECONDS);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "starting", "done:IllegalStateException"), listener.events);
            try {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                fail("Expected an ExecutionException");
            } catch (ExecutionException e) {
                assertEquals(cause, e.getCause());
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelBeforeStartGivesAbortedThenDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            // A long delay: the task is cancelled while still in the timer.
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
            }, listener), 10, TimeUnit.SECONDS);
            assertTrue(future.cancel(false));
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
            assertThrows(CancellationException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelDuringTheRunGivesAbortedThenDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        CountDownLatch release = new CountDownLatch(1);
        try {
            RecordingListener listener = new RecordingListener();
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }, listener), 50, TimeUnit.MILLISECONDS);
            // Wait for the task to start: the "starting" event is recorded.
            assertTrue(listener.awaitStarting(), "taskStarting was not called");
            assertTrue(future.cancel(true));
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "starting", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void throwingListenerDoesNotChangeTheOutcome() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            ManagedTaskListener throwing = new ManagedTaskListener() {
                @Override
                public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
                    throw new IllegalStateException("submitted");
                }

                @Override
                public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task,
                        Throwable exception) {
                    throw new IllegalStateException("aborted");
                }

                @Override
                public void taskDone(Future<?> future, ManagedExecutorService executor, Object task,
                        Throwable exception) {
                    throw new IllegalStateException("done");
                }

                @Override
                public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
                    throw new IllegalStateException("starting");
                }
            };
            // The listener throws on every event: the get() must still return the result.
            ScheduledFuture<String> future = executor.schedule(new TestCallable("result", throwing), 50,
                    TimeUnit.MILLISECONDS);
            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void throwingListenerDoesNotChangeACancellation() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            ManagedTaskListener throwing = new ManagedTaskListener() {
                @Override
                public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
                    throw new IllegalStateException("submitted");
                }

                @Override
                public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task,
                        Throwable exception) {
                    throw new IllegalStateException("aborted");
                }

                @Override
                public void taskDone(Future<?> future, ManagedExecutorService executor, Object task,
                        Throwable exception) {
                    throw new IllegalStateException("done");
                }

                @Override
                public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
                    throw new IllegalStateException("starting");
                }
            };
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
            }, throwing), 10, TimeUnit.SECONDS);
            assertTrue(future.cancel(false));
            assertTrue(future.isCancelled());
            assertThrows(CancellationException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aBeginThatThrowsCompletesExceptionallyAndGetReturns() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            // The captured value "fail" makes the snapshot begin() throw when the
            // task runs. The already begun snapshots are ended by the capture,
            // the future completes exceptionally and get() returns, not hangs.
            TestThreadContextProvider.VALUE.set("fail");
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
            }, listener), 50, TimeUnit.MILLISECONDS);
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            // The task never ran: no "starting" event, but "done" was fired with the failure.
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "done:IllegalStateException"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void listenerRunsInTheCapturedContext() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            TestThreadContextProvider.VALUE.set("scheduling-thread");
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
            }, listener), 50, TimeUnit.MILLISECONDS);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            // Every event saw the context captured at scheduling time.
            assertEquals(3, listener.contexts.size());
            for (String context : listener.contexts) {
                assertEquals("scheduling-thread", context);
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getFromABoundedTaskOnAScheduledFutureDoesNotDeadlock() throws Exception {
        // A bound of one: the submitted task holds the only permit and waits on
        // the scheduled future. The scheduled task takes no permit: it runs
        // although the bound is taken, and the waiting task's get() gives its
        // permit back while it waits.
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("bounded-scheduled-listener",
                new ExecutorSettings(true, 1), null);
        try {
            AtomicReference<String> outcome = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            executor.execute(() -> {
                try {
                    ScheduledFuture<String> scheduled = executor.schedule(() -> "scheduled-result", 100,
                            TimeUnit.MILLISECONDS);
                    outcome.set(scheduled.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (Exception e) {
                    outcome.set(e.getClass().getSimpleName());
                } finally {
                    done.countDown();
                }
            });
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the waiting task did not complete");
            assertEquals("scheduled-result", outcome.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getWithTimeoutFromABoundedTaskOnAScheduledFutureDoesNotDeadlock() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("bounded-scheduled-timed",
                new ExecutorSettings(true, 1), null);
        try {
            AtomicReference<String> outcome = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            executor.execute(() -> {
                try {
                    ScheduledFuture<String> scheduled = executor.schedule(() -> "timed-result", 100,
                            TimeUnit.MILLISECONDS);
                    outcome.set(scheduled.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (Exception e) {
                    outcome.set(e.getClass().getSimpleName());
                } finally {
                    done.countDown();
                }
            });
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the waiting task did not complete");
            assertEquals("timed-result", outcome.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskSubmittedDoesNotArmTheTimer() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener() {
                @Override
                public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
                    super.taskSubmitted(future, executor, task);
                    future.cancel(false);
                }
            };
            ScheduledFuture<?> future = executor.schedule(new TestRunnable(() -> {
            }, listener), 10, TimeUnit.SECONDS);
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
            // The future was never armed: no remaining delay.
            assertEquals(0, future.getDelay(TimeUnit.NANOSECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    /** A runnable task that implements {@link ManagedTask} to provide a listener. */
    static class TestRunnable implements Runnable, ManagedTask {
        private final Runnable delegate;
        private final ManagedTaskListener listener;

        TestRunnable(Runnable delegate, ManagedTaskListener listener) {
            this.delegate = delegate;
            this.listener = listener;
        }

        @Override
        public void run() {
            delegate.run();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return listener;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** A callable task that implements {@link ManagedTask} to provide a listener. */
    static class TestCallable implements java.util.concurrent.Callable<String>, ManagedTask {
        private final String result;
        private final ManagedTaskListener listener;

        TestCallable(String result, ManagedTaskListener listener) {
            this.result = result;
            this.listener = listener;
        }

        @Override
        public String call() {
            return result;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return listener;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** Records the listener events and the context value seen by each event. */
    static class RecordingListener implements ManagedTaskListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> contexts = new CopyOnWriteArrayList<>();
        final List<ManagedExecutorService> executors = new CopyOnWriteArrayList<>();
        private final CountDownLatch starting = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);

        boolean awaitStarting() throws InterruptedException {
            return starting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        boolean awaitDone() throws InterruptedException {
            return done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void recordEvent(String event, ManagedExecutorService executor) {
            events.add(event);
            contexts.add(TestThreadContextProvider.VALUE.get());
            executors.add(executor);
        }

        @Override
        public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
            recordEvent("submitted", executor);
        }

        @Override
        public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task, Throwable exception) {
            recordEvent("aborted:" + exception.getClass().getSimpleName(), executor);
        }

        @Override
        public void taskDone(Future<?> future, ManagedExecutorService executor, Object task, Throwable exception) {
            recordEvent("done:" + (exception == null ? "null" : exception.getClass().getSimpleName()), executor);
            done.countDown();
        }

        @Override
        public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
            recordEvent("starting", executor);
            starting.countDown();
        }
    }
}
