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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The lifecycle events of a task submitted to the managed executor of
 * {@link Huygens}: a task implementing {@link ManagedTask} provides a
 * {@link ManagedTaskListener} that is notified of the submission, the start,
 * the completion and the abortion of the task.
 */
class ManagedTaskListenerTest {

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

    private static ManagedExecutorService executor() {
        return Huygens.managedExecutorService("listener",
                ExecutorSettings.defaults(), Huygens.contextService(ContextServiceSettings.defaults()));
    }

    @Test
    void eventsComeInOrderSubmittedStartingDone() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            Future<?> future = executor.submit(new TestTask(() -> { }, listener));
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "starting", "done:null"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void eventsComeInOrderSubmittedStartingDoneForImmediateTask() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            // A task that returns a value immediately, without blocking.
            Future<String> future = executor.submit(new TestCallable("result", listener));
            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "starting", "done:null"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void cancelBeforeStartGivesAbortedThenDone() throws Exception {
        // A bound of one async task: the first task holds the permit, so the
        // second one stays queued and can be cancelled before it starts.
        ManagedExecutorService executor = Huygens.managedExecutorService("listener",
                new ExecutorSettings(true, 1), Huygens.contextService(ContextServiceSettings.defaults()));
        try {
            RecordingListener listener = new RecordingListener();
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            executor.execute(() -> {
                blockerStarted.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // This task is queued: no permit is free until the blocker releases.
            Future<?> future = executor.submit(new TestTask(() -> { }, listener));
            assertTrue(future.cancel(false));
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void cancelOfATaskThatReturnsAtOnceStillGivesAbortedThenDone() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            // The task returns as soon as it sees the cancellation, so its thread ends
            // while cancel() is still running: taskAborted must not be lost.
            for (int i = 0; i < 200; i++) {
                RecordingListener listener = new RecordingListener();
                CountDownLatch running = new CountDownLatch(1);
                AtomicReference<Future<?>> self = new AtomicReference<>();
                CountDownLatch published = new CountDownLatch(1);
                self.set(executor.submit(new TestTask(() -> {
                    running.countDown();
                    try {
                        published.await();
                    } catch (InterruptedException _) {
                        return;
                    }
                    while (!self.get().isCancelled()) {
                        Thread.onSpinWait();
                    }
                }, listener)));
                published.countDown();
                assertTrue(running.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

                assertTrue(self.get().cancel(true));

                assertTrue(listener.awaitDone(), "taskDone was not called");
                assertEquals(List.of("submitted", "starting", "aborted:CancellationException",
                        "done:CancellationException"), listener.events, "iteration " + i);
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void throwingTaskGivesDoneWithTheCause() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            IllegalStateException cause = new IllegalStateException("boom");
            Future<?> future = executor.submit(new TestTask(() -> {
                throw cause;
            }, listener));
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
    void throwingListenerDoesNotHangGet() throws Exception {
        ManagedExecutorService executor = executor();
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
            Future<String> future = executor.submit(new TestCallable("result", throwing));
            // The listener throws on every event: the get() must still return the result.
            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void listenerRunsInTheCapturedContext() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            TestThreadContextProvider.VALUE.set("submitter");
            Future<?> future = executor.submit(new TestTask(() -> { }, listener));
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            // Every event saw the context captured at submission time.
            assertEquals(3, listener.contexts.size());
            for (String context : listener.contexts) {
                assertEquals("submitter", context);
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    /** A runnable task that implements {@link ManagedTask} to provide a listener. */
    static class TestTask implements Runnable, ManagedTask {
        private final Runnable delegate;
        private final ManagedTaskListener listener;

        TestTask(Runnable delegate, ManagedTaskListener listener) {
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
        private final CountDownLatch done = new CountDownLatch(1);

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
        }
    }

    @Test
    void invokeAnyFiresListenerEventsWithThisExecutor() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            RecordingListener listener = new RecordingListener();
            String result = executor.invokeAny(List.of(new TestCallable("result", listener)));
            assertEquals("result", result);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            // The listener must see the three events, each with this executor.
            assertEquals(List.of("submitted", "starting", "done:null"), listener.events);
            for (ManagedExecutorService seen : listener.executors) {
                assertEquals(executor, seen, "The listener saw a null or different executor");
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void invokeAnyReturnsOrThrowsAfterShutdown() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("invokeAnyShutdown",
                new ExecutorSettings(true, 1), Huygens.contextService(ContextServiceSettings.defaults()));
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch blockerStarted = new CountDownLatch(1);
            // Hold the single permit so the invokeAny tasks stay queued.
            executor.execute(() -> {
                blockerStarted.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            // invokeAny on another thread: its tasks are queued, none can run.
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            CountDownLatch invokeReturned = new CountDownLatch(1);
            Thread invoking = new Thread(() -> {
                try {
                    executor.invokeAny(List.of(() -> "a", () -> "b"));
                } catch (Throwable t) {
                    outcome.set(t);
                } finally {
                    invokeReturned.countDown();
                }
            });
            invoking.start();
            // Give invokeAny time to submit its tasks (they queue on the bound): none
            // can run, so invokeAny is still waiting when the wait ends.
            assertFalse(invokeReturned.await(200, TimeUnit.MILLISECONDS));
            Huygens.shutdown(executor);
            // invokeAny must return or throw, not hang.
            invoking.join(TIMEOUT_SECONDS * 1000);
            assertFalse(invoking.isAlive(), "invokeAny hung after Huygens.shutdown");
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }
}
