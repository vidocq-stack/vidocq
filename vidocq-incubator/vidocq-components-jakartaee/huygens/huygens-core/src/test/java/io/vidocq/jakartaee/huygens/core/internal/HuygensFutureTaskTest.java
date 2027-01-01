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
package io.vidocq.jakartaee.huygens.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.ExecutorSettings;
import io.vidocq.jakartaee.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The {@link HuygensFutureTask} built directly, without the executor: the context
 * captured at construction is applied by {@code run()}, the listener events are
 * fired with that capture, and the waits give back the permit of the executor
 * once {@code taskSubmitted} named a Huygens executor.
 */
class HuygensFutureTaskTest {

    private static final long TIMEOUT_SECONDS = 10;

    private HuygensContextService context;
    private ClassLoader initialTccl;
    private ClassLoader marker;

    @BeforeEach
    void setUp() {
        context = new HuygensContextService(ContextServiceSettings.defaults());
        initialTccl = Thread.currentThread().getContextClassLoader();
        marker = new ClassLoader() {
        };
    }

    @AfterEach
    void tearDown() {
        Thread.currentThread().setContextClassLoader(initialTccl);
    }

    /** Runs the action while the marker is the context class loader of this thread. */
    private <T> T register(Supplier<T> action) {
        try {
            Thread.currentThread().setContextClassLoader(marker);
            return action.get();
        } finally {
            Thread.currentThread().setContextClassLoader(initialTccl);
        }
    }

    @Test
    void theCallableConstructorAppliesTheCapturedContext() throws Exception {
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        HuygensFutureTask<String> task = register(() -> new HuygensFutureTask<>(() -> {
            seen.set(Thread.currentThread().getContextClassLoader());
            return "result";
        }, context));
        Thread worker = new Thread(task);
        worker.start();
        worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertEquals("result", task.get());
        assertEquals(marker, seen.get());
    }

    @Test
    void theRunnableConstructorAppliesTheCapturedContextAndTheResult() throws Exception {
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        HuygensFutureTask<String> task = register(() -> new HuygensFutureTask<>(() -> {
            seen.set(Thread.currentThread().getContextClassLoader());
        }, "result", context));
        Thread worker = new Thread(task);
        worker.start();
        worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertEquals("result", task.get());
        assertEquals(marker, seen.get());
    }

    @Test
    void aTaskWithoutContextRunsPlain() throws Exception {
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        ClassLoader expected = Thread.currentThread().getContextClassLoader();
        HuygensFutureTask<String> task = new HuygensFutureTask<>(() -> {
            seen.set(Thread.currentThread().getContextClassLoader());
            return "result";
        }, null);
        Thread worker = new Thread(task);
        worker.start();
        worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertEquals("result", task.get());
        // No capture: the task runs with the context of its own thread.
        assertEquals(expected, seen.get());
    }

    @Test
    void cancelBeforeRunFiresAbortedAndDoneInTheCapturedContext() {
        RecordingListener listener = new RecordingListener();
        HuygensFutureTask<String> task = register(() -> new HuygensFutureTask<>(
                new ManagedCallable(listener), context));
        assertTrue(task.cancel(false));
        // Running a task cancelled before it started does nothing.
        task.run();
        assertEquals(List.of("aborted", "done"), listener.events);
        for (ClassLoader classLoader : listener.contexts) {
            assertEquals(marker, classLoader);
        }
        assertThrows(CancellationException.class, task::get);
    }

    @Test
    void cancelWithoutAContextFiresTheEventsPlainly() {
        RecordingListener listener = new RecordingListener();
        HuygensFutureTask<String> task = new HuygensFutureTask<>(new ManagedCallable(listener), null);
        assertTrue(task.cancel(false));
        assertEquals(List.of("aborted", "done"), listener.events);
    }

    @Test
    void taskSubmittedNotifiesTheListener() {
        RecordingListener listener = new RecordingListener();
        ManagedCallable callable = new ManagedCallable(listener);
        HuygensFutureTask<String> task = new HuygensFutureTask<>(callable, context);
        task.taskSubmitted(null);
        assertEquals(List.of("submitted"), listener.events);
        assertEquals(List.of(task), listener.futures);
        assertEquals(List.of(callable), listener.tasks);
    }

    @Test
    void theWaitsGiveBackThePermitOfAHuygensExecutor() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("future-task",
                ExecutorSettings.defaults(), null);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // A task that blocks: its get(timeout) waits without the permit and times out.
            HuygensFutureTask<String> blocking = new HuygensFutureTask<>(() -> {
                release.await();
                return "done";
            }, context);
            blocking.taskSubmitted(executor);
            Thread runner = new Thread(blocking);
            runner.start();
            assertThrows(TimeoutException.class, () -> blocking.get(50, TimeUnit.MILLISECONDS));
            release.countDown();
            runner.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertEquals("done", blocking.get());

            // Once the executor named by taskSubmitted is not a Huygens one, the
            // waits go straight to the JDK implementation.
            HuygensFutureTask<String> plain = new HuygensFutureTask<>(() -> "result", context);
            plain.taskSubmitted(null);
            plain.run();
            assertEquals("result", plain.get());
            assertEquals("result", plain.get(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    /** A callable that implements {@link ManagedTask} to provide a listener. */
    private static final class ManagedCallable implements java.util.concurrent.Callable<String>, ManagedTask {
        private final ManagedTaskListener listener;

        ManagedCallable(ManagedTaskListener listener) {
            this.listener = listener;
        }

        @Override
        public String call() {
            return "result";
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

    /** Records the listener events and the context seen by each event. */
    private static final class RecordingListener implements ManagedTaskListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<ClassLoader> contexts = new CopyOnWriteArrayList<>();
        final List<Future<?>> futures = new CopyOnWriteArrayList<>();
        final List<Object> tasks = new CopyOnWriteArrayList<>();

        private void recordEvent(String event, Future<?> future, Object task) {
            events.add(event);
            contexts.add(Thread.currentThread().getContextClassLoader());
            futures.add(future);
            tasks.add(task);
        }

        @Override
        public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
            recordEvent("submitted", future, task);
        }

        @Override
        public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task,
                Throwable exception) {
            recordEvent("aborted", future, task);
        }

        @Override
        public void taskDone(Future<?> future, ManagedExecutorService executor, Object task,
                Throwable exception) {
            recordEvent("done", future, task);
        }

        @Override
        public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
            recordEvent("starting", future, task);
        }
    }
}
