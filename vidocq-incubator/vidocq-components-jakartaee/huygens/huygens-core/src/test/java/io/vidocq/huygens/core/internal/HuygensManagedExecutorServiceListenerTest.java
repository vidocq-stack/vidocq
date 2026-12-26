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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The {@link ManagedTaskListener} callbacks of the plain executor (H7, the Concurrency TCK
 * {@code ManagedTaskListener} and {@code ManagedExecutors} tests): submitted, starting and
 * done around every submitted {@link ManagedTask}, done carrying the failure, aborted then
 * done on a cancellation.
 */
class HuygensManagedExecutorServiceListenerTest {

    private static final long TIMEOUT_SECONDS = 10;

    /** A Runnable that also carries ManagedTask metadata. */
    static final class ManagedRunnable implements Runnable, ManagedTask {
        private final ManagedTask metadata;
        private final Runnable delegate;

        ManagedRunnable(ManagedTask metadata, Runnable delegate) {
            this.metadata = metadata;
            this.delegate = delegate;
        }

        @Override
        public void run() {
            delegate.run();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return metadata.getManagedTaskListener();
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return metadata.getExecutionProperties();
        }
    }

    /** A Callable that also carries ManagedTask metadata. */
    static final class ManagedCallable<V> implements Callable<V>, ManagedTask {
        private final ManagedTask metadata;
        private final Callable<V> delegate;

        ManagedCallable(ManagedTask metadata, Callable<V> delegate) {
            this.metadata = metadata;
            this.delegate = delegate;
        }

        @Override
        public V call() throws Exception {
            return delegate.call();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return metadata.getManagedTaskListener();
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return metadata.getExecutionProperties();
        }
    }

    static final class RecordingListener implements ManagedTaskListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch terminal = new CountDownLatch(1);
        volatile Throwable lastFailure;

        @Override
        public void taskSubmitted(Future<?> future, ManagedExecutorService executor, Object task) {
            events.add("submitted");
        }

        @Override
        public void taskStarting(Future<?> future, ManagedExecutorService executor, Object task) {
            events.add("starting");
        }

        @Override
        public void taskDone(Future<?> future, ManagedExecutorService executor, Object task, Throwable ex) {
            lastFailure = ex;
            events.add("done");
            terminal.countDown();
        }

        @Override
        public void taskAborted(Future<?> future, ManagedExecutorService executor, Object task, Throwable ex) {
            events.add("aborted");
        }
    }

    private static ManagedTask metadata(ManagedTaskListener listener) {
        return metadata(listener, Map.of());
    }

    private static ManagedTask metadata(ManagedTaskListener listener, Map<String, String> props) {
        return new ManagedTask() {
            @Override
            public ManagedTaskListener getManagedTaskListener() {
                return listener;
            }

            @Override
            public Map<String, String> getExecutionProperties() {
                return props;
            }
        };
    }

    @Test
    void submitCallableNotifiesTheListenerAndCompletes() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var listener = new RecordingListener();
            var task = new ManagedCallable<>(metadata(listener), () -> "result");

            Future<String> future = executor.submit(task);

            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // FutureTask.get() returns as soon as the state is NORMAL, before done() fires
            // taskDone on the worker thread: wait until the listener saw it (BUG-20261226-71)
            assertTrue(listener.terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "done"), listener.events);
            assertNull(listener.lastFailure);
        }
    }

    @Test
    void submitRunnableNotifiesTheListener() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var listener = new RecordingListener();
            var ran = new CountDownLatch(1);
            var task = new ManagedRunnable(metadata(listener), ran::countDown);

            Future<?> future = executor.submit(task);

            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(ran.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // FutureTask.get() returns before done() fires taskDone on the worker thread
            // (BUG-20261226-71): wait until the listener saw it
            assertTrue(listener.terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "done"), listener.events);
        }
    }

    @Test
    void submitRunnableWithResultNotifiesTheListener() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var listener = new RecordingListener();
            var task = new ManagedRunnable(metadata(listener), () -> { });

            Future<String> future = executor.submit(task, "the-result");

            assertEquals("the-result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // FutureTask.get() returns before done() fires taskDone on the worker thread
            // (BUG-20261226-71): wait until the listener saw it
            assertTrue(listener.terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "done"), listener.events);
        }
    }

    @Test
    void aFailingTaskGetsTaskDoneWithTheCause() throws InterruptedException {
        try (var executor = new HuygensManagedExecutorService()) {
            var listener = new RecordingListener();
            var failure = new IllegalStateException("boom");
            var task = new ManagedCallable<String>(metadata(listener), () -> {
                throw failure;
            });

            Future<String> future = executor.submit(task);

            var thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertSame(failure, thrown.getCause());
            // FutureTask.get() returns before done() fires taskDone on the worker thread
            // (BUG-20261226-71): wait until the listener saw it
            assertTrue(listener.terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "done"), listener.events);
            assertSame(failure, listener.lastFailure, "taskDone carries the task's failure (spec javadoc)");
        }
    }

    @Test
    void aCancelDuringTheRunAbortsThenCompletesTheListener() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var listener = new RecordingListener();
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var task = new ManagedRunnable(metadata(listener), () -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });

            Future<?> future = executor.submit(task);
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            assertTrue(future.cancel(true));
            release.countDown();

            assertTrue(future.isCancelled());
            assertTrue(future.isDone());
            // done() runs on the cancelling thread: wait until the listener saw taskDone
            assertTrue(listener.terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "aborted", "done"), listener.events);
        }
    }

    @Test
    void aPlainTaskStillSubmitsNormally() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            Future<String> future = executor.submit(() -> "plain");
            assertEquals("plain", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void theExecutionPropertiesReachTheContextProviders() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of(provider)))) {
            var listener = new RecordingListener();
            var task = new ManagedCallable<>(metadata(listener, Map.of(ManagedTask.IDENTITY_NAME, "my-task")),
                    () -> "result");

            executor.submit(task).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertEquals("my-task", provider.lastProps.get(ManagedTask.IDENTITY_NAME),
                    "the execution properties reach the context providers");
        }
    }
}
