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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import jakarta.enterprise.concurrent.ManageableThread;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The {@link HuygensThreadFactory} built directly: the context captured at the
 * factory creation is applied to the platform and virtual threads and to the
 * fork/join workers, the shutdown branches, and a factory without a context
 * service, which runs its tasks plainly.
 */
class HuygensThreadFactoryTest {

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
    void thePlatformThreadRunsItsTaskInTheCapturedContext() throws Exception {
        HuygensThreadFactory factory = register(
                () -> new HuygensThreadFactory("platform", context, Thread.NORM_PRIORITY, false));
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        Thread thread = factory.newThread(() -> seen.set(Thread.currentThread().getContextClassLoader()));
        assertFalse(thread.isVirtual());
        assertInstanceOf(ManageableThread.class, thread);
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertSame(marker, seen.get());
    }

    @Test
    void theVirtualThreadRunsItsTaskInTheCapturedContext() throws Exception {
        HuygensThreadFactory factory = register(
                () -> new HuygensThreadFactory("virtual", context, Thread.NORM_PRIORITY, true));
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        Thread thread = factory.newThread(() -> seen.set(Thread.currentThread().getContextClassLoader()));
        assertTrue(thread.isVirtual());
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertSame(marker, seen.get());
    }

    @Test
    void aFactoryWithoutAContextServiceRunsItsTasksPlainly() throws Exception {
        ClassLoader expected = Thread.currentThread().getContextClassLoader();
        HuygensThreadFactory factory = new HuygensThreadFactory("plain", null, Thread.NORM_PRIORITY, false);
        AtomicReference<ClassLoader> seenPlatform = new AtomicReference<>();
        Thread platform = factory.newThread(() -> seenPlatform.set(Thread.currentThread().getContextClassLoader()));
        platform.start();
        platform.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        // No capture: the task runs with the context of its own thread.
        assertSame(expected, seenPlatform.get());

        HuygensThreadFactory virtualFactory = new HuygensThreadFactory("plain-virtual", null,
                Thread.NORM_PRIORITY, true);
        AtomicReference<ClassLoader> seenVirtual = new AtomicReference<>();
        Thread virtual = virtualFactory.newThread(() -> seenVirtual.set(Thread.currentThread().getContextClassLoader()));
        virtual.start();
        virtual.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertSame(expected, seenVirtual.get());
    }

    @Test
    void aPlatformThreadCreatedAfterTheShutdownIsBornShutDown() throws Exception {
        HuygensThreadFactory factory = new HuygensThreadFactory("shutdown", context, Thread.NORM_PRIORITY, false);
        factory.shutdownByHuygens();
        AtomicBoolean ran = new AtomicBoolean();
        Thread thread = factory.newThread(() -> ran.set(true));
        ManageableThread manageable = assertInstanceOf(ManageableThread.class, thread);
        assertTrue(manageable.isShutdown());
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertFalse(ran.get());
        assertTrue(thread.isInterrupted());
    }

    @Test
    void aVirtualThreadCreatedAfterTheShutdownDoesNotRunItsTask() throws Exception {
        HuygensThreadFactory factory = new HuygensThreadFactory("shutdown-virtual", context,
                Thread.NORM_PRIORITY, true);
        factory.shutdownByHuygens();
        AtomicBoolean ran = new AtomicBoolean();
        Thread thread = factory.newThread(() -> ran.set(true));
        assertTrue(thread.isVirtual());
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertFalse(ran.get());
        assertTrue(thread.isInterrupted());
    }

    @Test
    void theShutdownInterruptsTheThreadsNotTerminated() throws Exception {
        HuygensThreadFactory factory = new HuygensThreadFactory("interrupt", context, Thread.NORM_PRIORITY, false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> interrupted = new AtomicReference<>();
        Thread thread = factory.newThread(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                interrupted.set(e);
            }
        });
        thread.start();
        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        factory.shutdownByHuygens();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertFalse(thread.isAlive());
        assertInstanceOf(InterruptedException.class, interrupted.get());
    }

    @Test
    void theForkJoinWorkersRunInTheCapturedContext() throws Exception {
        HuygensThreadFactory factory = register(
                () -> new HuygensThreadFactory("forkjoin", context, Thread.NORM_PRIORITY, false));
        ForkJoinPool pool = new ForkJoinPool(2, factory, null, false);
        try {
            List<Callable<ClassLoader>> tasks = List.of(
                    () -> Thread.currentThread().getContextClassLoader(),
                    () -> Thread.currentThread().getContextClassLoader());
            List<Future<ClassLoader>> results = pool.invokeAll(tasks);
            for (Future<ClassLoader> result : results) {
                assertSame(marker, result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theForkJoinWorkersOfAFactoryWithoutContextRunPlainly() throws Exception {
        HuygensThreadFactory factory = new HuygensThreadFactory("forkjoin-plain", null, Thread.NORM_PRIORITY, false);
        ForkJoinPool pool = new ForkJoinPool(1, factory, null, false);
        try {
            Future<String> result = pool.submit(() -> "done");
            assertEquals("done", result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
