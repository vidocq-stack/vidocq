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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.core.container.VaubanContainerBuilder;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.util.AnnotationLiteral;
import org.junit.jupiter.api.Test;

/**
 * H5 (PLAN.md): {@code @ManagedThreadFactoryDefinition} read by the build compatible
 * extension — qualifiers produce an injectable bean, {@code virtual} and
 * {@code priority} are honored, a named {@code context} reference and an invalid
 * priority stop the deployment, and a definition without qualifiers is JNDI-only
 * (binding deferred, decision D5).
 */
class ThreadFactoryDefinitionTest {

    private static VaubanContainer start(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        for (Class<?> candidate : classes) {
            builder.addBeanClass(candidate);
        }
        return builder.build();
    }

    @Test
    void a_virtual_definition_produces_an_injectable_bean_creating_virtual_threads() {
        try (var container = start(DefinedThreadFactoryApplication.class, DefinedThreadFactoryConsumer.class)) {
            var consumer = container.select(DefinedThreadFactoryConsumer.class);

            assertTrue(consumer.allInjected(), "@Inject @MyQualifier ManagedThreadFactory");
            assertTrue(consumer.createsVirtualThreads(), "virtual = true is honored");
        }
    }

    @Test
    void a_platform_definition_produces_manageable_threads_with_the_requested_priority() {
        try (var container = start(PlatformThreadFactoryApplication.class, PlatformThreadFactoryConsumer.class)) {
            var consumer = container.select(PlatformThreadFactoryConsumer.class);

            assertTrue(consumer.createsManageablePlatformThreads(),
                    "virtual = false (the default) gives ManageableThread platform threads");
            assertEquals(Thread.MAX_PRIORITY, consumer.priority(), "the definition's priority is honored");
        }
    }

    @Test
    void a_definition_without_qualifiers_produces_no_injection_point_bean() {
        try (var container = start(JndiOnlyThreadFactoryApplication.class)) {
            assertNotNull(container.select(ManagedThreadFactory.class), "the default bean still resolves");
            assertTrue(container.getBeanManager()
                    .getBeans(ManagedThreadFactory.class, new AnnotationLiteral<MyQualifier>() { })
                    .isEmpty(), "no application qualifier matches the JNDI-only definition");
            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedThreadFactory.class,
                            new HuygensBindingLiteral("java:module/concurrent/JndiOnlyThreadFactory"))
                    .size(), "the internal binding qualifier marks the JNDI-only definition's bean (point 2)");
        }
    }

    @Test
    void a_context_reference_no_definition_has_stops_the_deployment() {
        var failure = assertThrows(DeploymentException.class,
                () -> start(NamedContextThreadFactoryApplication.class),
                "a context reference no @ContextServiceDefinition of the deployment has is refused at build");
        assertTrue(failure.getMessage().contains("java:global/concurrent/OtherContext"),
                "the message names the unresolvable reference: " + failure.getMessage());
    }

    @Test
    void an_invalid_priority_stops_the_deployment() {
        assertThrows(DeploymentException.class,
                () -> start(InvalidPriorityThreadFactoryApplication.class),
                "a priority outside [MIN_PRIORITY, MAX_PRIORITY] is refused at build");
    }
}
