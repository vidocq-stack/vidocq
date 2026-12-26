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
import io.vidocq.vauban.core.container.VaubanContainerBuilder;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.concurrent.ManageableThread;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): the default managed resources as CDI beans. The build compatible
 * extension registers them as synthetic {@code @ApplicationScoped} beans, so an
 * application injects them with a plain {@code @Inject} — no definition annotation
 * yet (PLAN.md H4, later step).
 */
class DefaultResourcesCdiTest {

    private static VaubanContainer start(Class<?>... beans) {
        VaubanContainerBuilder builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        for (Class<?> bean : beans) {
            builder.addBeanClass(bean);
        }
        return builder.build();
    }

    @Test
    void the_default_managed_executor_service_is_injectable_and_runs_tasks() throws Exception {
        try (var container = start()) {
            var executor = container.select(ManagedExecutorService.class);

            assertNotNull(executor, "the default ManagedExecutorService bean");
            assertEquals("ok", executor.submit(() -> "ok").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void the_default_managed_scheduled_executor_service_is_injectable_and_schedules() throws Exception {
        try (var container = start()) {
            var executor = container.select(ManagedScheduledExecutorService.class);

            assertNotNull(executor, "the default ManagedScheduledExecutorService bean");
            assertEquals("later", executor.schedule(() -> "later", 10, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void the_default_context_service_is_injectable_and_contextualizes() throws Exception {
        try (var container = start()) {
            var contextService = container.select(ContextService.class);

            assertNotNull(contextService, "the default ContextService bean");
            var seen = new AtomicReference<String>();
            Thread thread = Thread.ofVirtual()
                    .start(() -> contextService.contextualRunnable(() -> seen.set("ran")).run());
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertEquals("ran", seen.get(), "the contextual action ran on the other thread");
        }
    }

    @Test
    void the_default_managed_thread_factory_is_injectable_and_creates_platform_threads() {
        try (var container = start()) {
            var factory = container.select(ManagedThreadFactory.class);

            assertNotNull(factory, "the default ManagedThreadFactory bean");
            Thread thread = factory.newThread(() -> { });
            assertFalse(thread.isVirtual(),
                    "the default factory creates platform threads (the spec default, D4 revised 2026-12-25)");
            assertTrue(thread instanceof ManageableThread,
                    "platform threads implement ManageableThread (spec javadoc)");
        }
    }

    @Test
    void the_default_resources_are_injectable_into_an_application_bean() throws Exception {
        try (var container = start(Consumer.class)) {
            // select returns the client proxy of the @ApplicationScoped bean: fields are
            // read on the contextual instance, through its methods, never directly.
            var consumer = container.select(Consumer.class);

            assertTrue(consumer.allInjected(),
                    "@Inject ManagedExecutorService, ManagedScheduledExecutorService, ContextService");
            assertEquals("ok", consumer.runTask(), "the injected executor answers through its client proxy");
        }
    }

    @Test
    void the_default_executor_is_shut_down_by_its_disposer() {
        var executor = new DefaultManagedExecutorServiceCreator().create(null, null);

        new ManagedExecutorServiceDisposer().dispose(executor, null, null);

        // the lifecycle methods themselves throw IllegalStateException (spec): the shut
        // down is observed through the rejection of new tasks
        assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> { }),
                "the container close shuts the default executor down");
    }

    /** An application bean that injects the three default resources. */
    @ApplicationScoped
    public static class Consumer {

        @Inject
        ManagedExecutorService executor;

        @Inject
        ManagedScheduledExecutorService scheduled;

        @Inject
        ContextService contextService;

        boolean allInjected() {
            return executor != null && scheduled != null && contextService != null;
        }

        String runTask() throws Exception {
            return executor.submit(() -> "ok").get(5, TimeUnit.SECONDS);
        }
    }
}
