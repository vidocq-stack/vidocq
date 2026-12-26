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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.context.ApplicationScoped;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): {@code @Asynchronous} end to end on a real Vauban container — the
 * interceptor is registered by the build compatible extension, the default
 * {@code ManagedExecutorService} bean is injected into it, and the annotated method
 * runs on the executor's virtual thread.
 */
class AsynchronousEndToEndTest {

    private static VaubanContainer start() {
        return VaubanContainer.builder()
                .addBeanClass(HuygensCdiExtension.class)
                .addBeanClass(AsyncBean.class)
                .build();
    }

    @Test
    void an_asynchronous_method_runs_on_a_virtual_thread_and_completes_the_returned_future() throws Exception {
        try (var container = start()) {
            var bean = container.select(AsyncBean.class);

            var future = bean.greet("huygens");

            assertEquals("true:huygens", future.get(5, TimeUnit.SECONDS),
                    "the body ran on the managed executor's virtual thread");
        }
    }

    @Test
    void a_void_asynchronous_method_is_submitted_to_the_executor() throws Exception {
        try (var container = start()) {
            var bean = container.select(AsyncBean.class);
            var latch = new CountDownLatch(1);

            bean.touch(latch);

            assertTrue(latch.await(5, TimeUnit.SECONDS), "the void call ran asynchronously");
        }
    }

    @Test
    void a_non_future_return_type_is_refused() {
        try (var container = start()) {
            var bean = container.select(AsyncBean.class);

            assertThrows(UnsupportedOperationException.class, bean::number,
                    "@Asynchronous only supports void, Future and CompletionStage returns");
        }
    }

    /** An application bean with {@code @Asynchronous} methods. */
    @ApplicationScoped
    public static class AsyncBean {

        @Asynchronous
        public CompletableFuture<String> greet(String name) {
            // The body completes the container-supplied future, per the spec javadoc.
            return Asynchronous.Result.complete(Thread.currentThread().isVirtual() + ":" + name);
        }

        @Asynchronous
        public void touch(CountDownLatch latch) {
            latch.countDown();
        }

        @Asynchronous
        public int number() {
            return 42;
        }
    }
}
