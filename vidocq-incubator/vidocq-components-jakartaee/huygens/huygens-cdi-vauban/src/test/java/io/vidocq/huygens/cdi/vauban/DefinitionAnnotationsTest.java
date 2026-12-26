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
import jakarta.enterprise.util.AnnotationLiteral;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): the definition annotations — {@code @ManagedExecutorDefinition},
 * {@code @ManagedScheduledExecutorDefinition}, {@code @ContextServiceDefinition} —
 * read by the build compatible extension. A definition with qualifiers produces
 * an injectable bean; one without qualifiers is JNDI-only per the spec: no
 * injection point can match its bean, which carries the internal
 * {@link HuygensBinding} qualifier of its name instead (PLAN.md point 2); what the
 * engine does not implement yet stops the deployment with a clear message.
 */
class DefinitionAnnotationsTest {

    private static VaubanContainer start(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        for (Class<?> candidate : classes) {
            builder.addBeanClass(candidate);
        }
        return builder.build();
    }

    @Test
    void a_definition_with_qualifiers_produces_an_injectable_bean() throws Exception {
        try (var container = start(DefinedExecutorApplication.class, DefinedExecutorConsumer.class)) {
            var consumer = container.select(DefinedExecutorConsumer.class);

            assertTrue(consumer.allInjected(), "@Inject @MyQualifier MES and @MyContextQualifier ContextService");
            assertEquals("defined", consumer.runTask(), "the defined executor runs tasks");
            assertEquals("ran", consumer.runContextual(), "the defined context service contextualizes");
        }
    }

    @Test
    void a_definition_without_qualifiers_produces_no_injection_point_bean() {
        try (var container = start(JndiOnlyDefinitionApplication.class)) {
            assertNotNull(container.select(ManagedExecutorService.class), "the default bean still resolves");
            assertTrue(container.getBeanManager()
                    .getBeans(ManagedExecutorService.class, new AnnotationLiteral<MyQualifier>() {})
                    .isEmpty(), "no application qualifier matches the JNDI-only definition");
            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedExecutorService.class,
                            new HuygensBindingLiteral("java:module/concurrent/JndiOnly"))
                    .size(), "the internal binding qualifier marks the JNDI-only definition's bean (point 2)");
        }
    }

    @Test
    void repeatable_definitions_produce_one_bean_each() {
        try (var container = start(RepeatableDefinitionsApplication.class)) {
            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedExecutorService.class, new AnnotationLiteral<MyQualifier>() {}).size());
            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedExecutorService.class, new AnnotationLiteral<OtherQualifier>() {}).size());
        }
    }

    @Test
    void a_context_type_in_several_lists_stops_the_deployment() {
        assertThrows(DeploymentException.class,
                () -> start(OverlappingContextDefinitionApplication.class),
                "overlap across propagated/cleared/unchanged is an error (spec javadoc)");
    }

    @Test
    void a_tuning_attribute_is_honored_by_the_engine() {
        try (var container = start(TunedExecutorDefinitionApplication.class)) {
            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedExecutorService.class, new AnnotationLiteral<MyQualifier>() {}).size(),
                    "maxAsync no longer stops the deployment: the tuned definition produces its bean");
        }
    }
}
