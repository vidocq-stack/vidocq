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
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.inject.spi.DeploymentException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Point 2 (PLAN.md): the {@code context} attribute of a definition names another
 * {@code @ContextServiceDefinition} of the same deployment — the resource captures
 * with that definition's propagated/cleared/unchanged lists, resolved at build time.
 * The default reference keeps the all-propagated capture; a name no definition has
 * stops the deployment with a clear message.
 */
class ContextReferenceTest {

    private static VaubanContainer start(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        for (Class<?> candidate : classes) {
            builder.addBeanClass(candidate);
        }
        return builder.build();
    }

    @Test
    void an_executor_captures_with_the_treatments_of_its_named_context() throws Exception {
        try (var container = start(ContextRefApplication.class, ContextRefConsumer.class)) {
            var consumer = container.select(ContextRefConsumer.class);
            DiscoveredRecordingProvider.STATE.set("secret");
            try {
                assertNull(consumer.runOnExecutor(),
                        "the named context clears the Recording type on the execution thread");
                assertEquals("secret", DiscoveredRecordingProvider.STATE.get(),
                        "the submitting thread keeps its own context");
            } finally {
                DiscoveredRecordingProvider.STATE.remove();
            }
        }
    }

    @Test
    void the_default_executor_still_propagates_everything() throws Exception {
        try (var container = start(ContextRefApplication.class, ContextRefConsumer.class)) {
            var executor = container.select(ManagedExecutorService.class);
            DiscoveredRecordingProvider.STATE.set("secret");
            try {
                var seen = new AtomicReference<>("unset");
                executor.submit(() -> seen.set(DiscoveredRecordingProvider.STATE.get())).get(5, TimeUnit.SECONDS);

                assertEquals("secret", seen.get(), "the default reference propagates every context type");
            } finally {
                DiscoveredRecordingProvider.STATE.remove();
            }
        }
    }

    @Test
    void a_scheduled_executor_captures_with_the_treatments_of_its_named_context() throws Exception {
        try (var container = start(ContextRefApplication.class, ContextRefConsumer.class)) {
            var consumer = container.select(ContextRefConsumer.class);
            DiscoveredRecordingProvider.STATE.set("secret");
            try {
                assertNull(consumer.runOnScheduled(), "the scheduled task runs under the cleared context");
            } finally {
                DiscoveredRecordingProvider.STATE.remove();
            }
        }
    }

    @Test
    void a_thread_factory_captures_with_the_treatments_of_its_named_context() throws Exception {
        try (var container = start(ContextRefApplication.class, ContextRefConsumer.class)) {
            var consumer = container.select(ContextRefConsumer.class);
            DiscoveredRecordingProvider.STATE.set("secret");
            try {
                assertNull(consumer.runOnFactoryThread(),
                        "the thread runs under the context captured with the cleared treatment");
            } finally {
                DiscoveredRecordingProvider.STATE.remove();
            }
        }
    }

    @Test
    void a_context_reference_no_definition_has_stops_the_deployment() {
        var failure = assertThrows(DeploymentException.class,
                () -> start(UnknownContextReferenceApplication.class));

        assertTrue(failure.getMessage().contains("java:global/concurrent/NoSuchContext"),
                "the message names the unresolvable reference: " + failure.getMessage());
    }
}
