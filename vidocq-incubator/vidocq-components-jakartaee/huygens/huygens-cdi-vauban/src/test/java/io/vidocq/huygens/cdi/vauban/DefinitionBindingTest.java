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
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Point 2 (PLAN.md): the {@link HuygensDefinitions} bean the build compatible
 * extension produces lists the deployment's definitions — name, kind, qualifier
 * class names — for the naming service that binds each name to its bean.
 */
class DefinitionBindingTest {

    private static VaubanContainer start(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        for (Class<?> candidate : classes) {
            builder.addBeanClass(candidate);
        }
        return builder.build();
    }

    @Test
    void the_listing_records_each_definition_with_its_kind_and_qualifiers() {
        try (var container = start(ContextRefApplication.class)) {
            var listing = container.select(HuygensDefinitions.class);

            assertEquals(List.of(
                    new HuygensDefinitions.Definition("java:module/concurrent/ClearedContext",
                            HuygensDefinitionsCreator.CONTEXT, List.of(MyContextQualifier.class.getName())),
                    new HuygensDefinitions.Definition("java:module/concurrent/ContextRefExecutor",
                            HuygensDefinitionsCreator.EXECUTOR, List.of(MyQualifier.class.getName())),
                    new HuygensDefinitions.Definition("java:module/concurrent/ContextRefScheduled",
                            HuygensDefinitionsCreator.SCHEDULED, List.of(OtherQualifier.class.getName())),
                    new HuygensDefinitions.Definition("java:module/concurrent/ContextRefThreadFactory",
                            HuygensDefinitionsCreator.THREAD_FACTORY, List.of(MyQualifier.class.getName()))),
                    listing.definitions(), "sorted by name, each with its kind and qualifier class names");
        }
    }

    @Test
    void a_jndi_only_definition_is_listed_without_qualifiers() {
        try (var container = start(JndiOnlyDefinitionApplication.class)) {
            var listing = container.select(HuygensDefinitions.class);

            assertEquals(List.of(new HuygensDefinitions.Definition("java:module/concurrent/JndiOnly",
                    HuygensDefinitionsCreator.EXECUTOR, List.of())), listing.definitions());
        }
    }

    @Test
    void a_deployment_without_definitions_gets_no_listing() {
        try (var container = start()) {
            assertTrue(container.getBeanManager().getBeans(HuygensDefinitions.class).isEmpty(),
                    "no definition, no listing bean");
        }
    }
}
