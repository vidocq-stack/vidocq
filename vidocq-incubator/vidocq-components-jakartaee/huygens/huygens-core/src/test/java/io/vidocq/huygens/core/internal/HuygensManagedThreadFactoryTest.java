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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManageableThread;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * H5 (PLAN.md): {@code ManagedThreadFactory} — virtual threads by default (decision D4),
 * each task running with the context of the thread that created the factory (spec
 * javadoc); platform threads implement {@link ManageableThread} when the factory is
 * asked for platform threads.
 */
class HuygensManagedThreadFactoryTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void theDefaultFactoryCreatesPlatformThreads() {
        var factory = Huygens.defaultManagedThreadFactory();

        Thread thread = factory.newThread(() -> { });

        assertFalse(thread.isVirtual(),
                "the default factory creates platform threads (the spec default, D4 revised 2026-12-25)");
        assertTrue(thread instanceof ManageableThread,
                "platform threads implement ManageableThread (spec javadoc)");
        assertFalse(((ManageableThread) thread).isShutdown(), "a fresh factory marks no thread for shutdown");
    }

    @Test
    void theTaskRunsWithTheContextOfTheThreadThatCreatedTheFactory() throws Exception {
        var provider = new RecordingThreadContextProvider();
        provider.state.set("alice");
        var factory = Huygens.defaultManagedThreadFactory(List.of(provider));
        provider.state.set("bob");
        var seen = new AtomicReference<String>();

        Thread thread = factory.newThread(() -> seen.set(provider.state.get()));
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

        assertEquals("alice", seen.get(),
                "the task runs with the context of the factory's creator (spec javadoc)");
        assertEquals("bob", provider.state.get(), "the creating thread is left untouched");
    }

    @Test
    void aPlatformFactoryCreatesManageableThreadsWithTheRequestedPriority() {
        var provider = new RecordingThreadContextProvider();
        var factory = Huygens.managedThreadFactory(List.of(provider), false, Thread.MAX_PRIORITY);

        Thread thread = factory.newThread(() -> { });

        assertFalse(thread.isVirtual(), "virtual = false asks for platform threads");
        assertTrue(thread instanceof ManageableThread,
                "platform threads implement ManageableThread (spec javadoc)");
        assertEquals(Thread.MAX_PRIORITY, thread.getPriority(), "the definition's priority is honored");
    }

    @Test
    void shutdownMarksThePlatformThreadsForShutdown() {
        var provider = new RecordingThreadContextProvider();
        var factory = Huygens.managedThreadFactory(List.of(provider), false, Thread.NORM_PRIORITY);
        Thread thread = factory.newThread(() -> { });
        assertFalse(((ManageableThread) thread).isShutdown());

        Huygens.shutdownManagedThreadFactory(factory);

        assertTrue(((ManageableThread) thread).isShutdown(),
                "the factory shutdown marks its threads (ManageableThread contract)");
    }

    @Test
    void theForkJoinWorkerThreadRunsWithTheFactoryCreatorsContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        provider.state.set("alice");
        var factory = Huygens.defaultManagedThreadFactory(List.of(provider));
        provider.state.set("bob");
        var seen = new AtomicReference<String>();
        try (var pool = new ForkJoinPool(1, factory, null, false)) {
            pool.submit(() -> seen.set(provider.state.get())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        assertEquals("alice", seen.get(),
                "the ForkJoinWorkerThread runs with the context of the factory's creator, not the submitter's");
    }

    @Test
    void newThreadAfterStopThrowsIllegalStateException() {
        var factory = Huygens.defaultManagedThreadFactory();
        Huygens.shutdownManagedThreadFactory(factory);
        Runnable task = () -> { };

        assertThrows(IllegalStateException.class, () -> factory.newThread(task),
                "a stopped factory refuses new threads (Concurrency 3.1, ManagedThreadFactory provider requirements)");
    }
}
