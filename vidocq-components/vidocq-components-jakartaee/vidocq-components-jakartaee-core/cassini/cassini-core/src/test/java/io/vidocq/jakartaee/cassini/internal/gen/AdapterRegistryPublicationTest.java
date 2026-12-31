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
package io.vidocq.jakartaee.cassini.internal.gen;

import io.vidocq.jakartaee.cassini.spi.gen.InjectionSupport;
import io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An adapter the registry hands out comes with its method ids, also while another thread is still adopting it. */
class AdapterRegistryPublicationTest {

    public static class SharedResource {
        public String hello() {
            return "hello";
        }
    }

    /** Blocks the first caller of {@link #methodKeys()}: that caller is in the middle of adopting the adapter. */
    static final class SlowKeysAdapter implements ResourceAdapter {
        final CountDownLatch adopting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);
        private final String key;

        SlowKeysAdapter(String key) {
            this.key = key;
        }

        @Override
        public String[] methodKeys() {
            if (first.getAndSet(false)) {
                adopting.countDown();
                await(release);
            }
            return new String[] {key};
        }

        @Override
        public void injectFields(Object target, InjectionSupport support, boolean injectParams) {
            // no field
        }

        @Override
        public Object invoke(int methodId, Object target, Object[] args) {
            return "hello";
        }
    }

    @AfterEach
    void cleanup() {
        AdapterRegistry.deregister(SharedResource.class);
    }

    @Test
    void anAdapterSeenDuringAnotherThreadsAdoptionHasItsMethodIds() throws Exception {
        Method hello = SharedResource.class.getMethod("hello");
        var slow = new SlowKeysAdapter(RuntimeAdapterGenerator.methodKey(hello));
        Thread adopter = Thread.ofVirtual()
                .start(() -> AdapterRegistry.adoptServiceAdapter(SharedResource.class, slow));
        try {
            await(slow.adopting);

            assertTrue(AdapterRegistry.lookup(SharedResource.class).isPresent());
            assertNotEquals(-1, AdapterRegistry.methodId(SharedResource.class, hello),
                    "an adapter without its method ids sends the request to the reflective dispatch");
        } finally {
            slow.release.countDown();
            adopter.join();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "the other thread did not get there");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
