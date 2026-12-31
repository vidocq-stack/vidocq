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
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManageableThread;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The managed thread factory of {@link Huygens}: the threads it creates (platform
 * and manageable, or virtual), the context they run their tasks in (the one of the
 * factory creation), the shutdown by {@link Huygens#shutdown(ManagedThreadFactory)}
 * and the fork/join pool integration.
 * <p>
 * The tests use the "Test" context type of {@link TestThreadContextProvider}, loaded
 * through {@link TestProviderFixtures} because the tests run on the module path.
 */
class ManagedThreadFactoryTest {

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
                } catch (IOException ignored) {
                    // Best-effort cleanup of the temporary directory.
                }
            });
        }
    }

    @BeforeEach
    void saveThreadState() {
        initialTccl = Thread.currentThread().getContextClassLoader();
        // The context service loads its providers with the ServiceLoader, which
        // uses the thread context class loader: the emitted test provider is
        // discovered through the loader of its own directory.
        Thread.currentThread().setContextClassLoader(providerLoader);
        TestThreadContextProvider.EVENTS.clear();
    }

    @AfterEach
    void restoreThreadState() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        TestThreadContextProvider.VALUE.remove();
    }

    private static ContextService contextService() {
        return Huygens.contextService(ContextServiceSettings.defaults());
    }

    @Test
    void threadsArePlatformAndManageable() {
        ManagedThreadFactory factory = Huygens.managedThreadFactory("platform", contextService(), Thread.NORM_PRIORITY, false);
        try {
            Thread thread = factory.newThread(() -> {
            });
            assertFalse(thread.isVirtual());
            ManageableThread manageable = assertInstanceOf(ManageableThread.class, thread);
            assertFalse(manageable.isShutdown());
            assertEquals(Thread.NORM_PRIORITY, thread.getPriority());
            assertTrue(thread.getName().startsWith("platform-"));
        } finally {
            Huygens.shutdown(factory);
        }
    }

    @Test
    void virtualFlagGivesVirtualThreads() {
        ManagedThreadFactory factory = Huygens.managedThreadFactory("virtual", contextService(), Thread.NORM_PRIORITY, true);
        try {
            Thread thread = factory.newThread(() -> {
            });
            assertTrue(thread.isVirtual());
            // Virtual threads do not implement ManageableThread (see the README).
            assertFalse(thread instanceof ManageableThread);
        } finally {
            Huygens.shutdown(factory);
        }
    }

    @Test
    void contextIsTheOneAtFactoryCreation() throws Exception {
        TestThreadContextProvider.VALUE.set("at-factory-creation");
        ManagedThreadFactory factory = Huygens.managedThreadFactory("context", contextService(), Thread.NORM_PRIORITY, false);
        TestThreadContextProvider.VALUE.set("changed-after-creation");
        try {
            AtomicReference<String> seen = new AtomicReference<>();
            Thread thread = factory.newThread(() -> seen.set(TestThreadContextProvider.VALUE.get()));
            thread.start();
            thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertEquals("at-factory-creation", seen.get());
        } finally {
            Huygens.shutdown(factory);
        }
    }

    @Test
    void afterShutdownNewThreadIsBornShutDown() throws Exception {
        ManagedThreadFactory factory = Huygens.managedThreadFactory("shutdown", contextService(), Thread.NORM_PRIORITY, false);
        Huygens.shutdown(factory);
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
    void forkJoinPoolAcceptsTheFactory() throws Exception {
        TestThreadContextProvider.VALUE.set("at-factory-creation");
        ManagedThreadFactory factory = Huygens.managedThreadFactory("forkjoin", contextService(), Thread.NORM_PRIORITY, false);
        ForkJoinPool pool = new ForkJoinPool(2, factory, null, false);
        try {
            List<Callable<String>> tasks = List.of(
                    TestThreadContextProvider.VALUE::get,
                    TestThreadContextProvider.VALUE::get,
                    TestThreadContextProvider.VALUE::get,
                    TestThreadContextProvider.VALUE::get);
            List<Future<String>> results = pool.invokeAll(tasks);
            for (Future<String> result : results) {
                assertEquals("at-factory-creation", result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
            Huygens.shutdown(factory);
        }
    }
}
