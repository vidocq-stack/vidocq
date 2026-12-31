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
package io.vidocq.jakartaee.vauban.core.container;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * An {@code Instance} injected into a long-lived bean is called by many threads at once: every
 * {@code @Dependent} instance it obtains is still destroyed exactly once, whether the caller destroys
 * it or the container does when the holder goes (BUG-20261214-14).
 */
@DisplayName("Instance: dependent instances obtained by several threads at once")
class InstanceConcurrencyTest {

    private static final int THREADS = 16;
    private static final int CALLS = 2_000;

    @Dependent
    public static class Part {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        @PostConstruct
        void start() {
            created.incrementAndGet();
        }

        @PreDestroy
        void end() {
            destroyed.incrementAndGet();
        }
    }

    @ApplicationScoped
    public static class Holder {
        @Inject
        Instance<Part> parts;

        /** Gets a part, and destroys every other one itself; the container destroys the rest. */
        public void use(int call) {
            var part = parts.get();
            if (call % 2 == 0) {
                parts.destroy(part);
            }
        }

        /** Iterates over the parts, and destroys every other one itself. */
        public void iterate(int call) {
            for (var part : parts) {
                if (call % 2 == 0) {
                    parts.destroy(part);
                }
            }
        }
    }

    @FunctionalInterface
    interface Call {
        void run(Holder holder, int call);
    }

    @BeforeEach
    void reset() {
        Part.created.set(0);
        Part.destroyed.set(0);
    }

    /** Runs the calls on the given number of threads, then closes the container. Returns what the threads threw. */
    private static List<Throwable> runAndClose(int threads, Call call) throws InterruptedException {
        var failures = new ConcurrentLinkedQueue<Throwable>();
        try (var container = VaubanContainer.builder().addBeanClass(Part.class).addBeanClass(Holder.class).build()) {
            var holder = container.select(Holder.class);
            var start = new CountDownLatch(1);
            var running = new ArrayList<Thread>();
            for (int t = 0; t < threads; t++) {
                running.add(Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < CALLS; i++) {
                            call.run(holder, i);
                        }
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException e) {
                        failures.add(e);
                    }
                }));
            }
            start.countDown();
            for (var thread : running) {
                thread.join();
            }
        }
        return new ArrayList<>(failures);
    }

    @Test
    @DisplayName("on one thread, get() and destroy(): every part is destroyed once (the control)")
    void oneThreadGet() throws InterruptedException {
        var failures = runAndClose(1, Holder::use);
        assertEquals(List.of(), failures, "no call throws");
        assertEquals(CALLS, Part.created.get(), "one part per call");
        assertEquals(Part.created.get(), Part.destroyed.get(), "every part is destroyed once");
    }

    @Test
    @DisplayName("on many threads, get() and destroy(): every part is destroyed once")
    void manyThreadsGet() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var failures = runAndClose(THREADS, Holder::use);
            assertEquals(List.of(), failures, "no call throws");
            assertEquals(THREADS * CALLS, Part.created.get(), "one part per call");
            assertEquals(Part.created.get(), Part.destroyed.get(), "every part is destroyed once");
        });
    }

    @Test
    @DisplayName("on many threads, iterator() and destroy(): every part is destroyed once")
    void manyThreadsIterate() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var failures = runAndClose(THREADS, Holder::iterate);
            assertEquals(List.of(), failures, "no call throws");
            assertEquals(THREADS * CALLS, Part.created.get(), "one part per call");
            assertEquals(Part.created.get(), Part.destroyed.get(), "every part is destroyed once");
        });
    }
}
