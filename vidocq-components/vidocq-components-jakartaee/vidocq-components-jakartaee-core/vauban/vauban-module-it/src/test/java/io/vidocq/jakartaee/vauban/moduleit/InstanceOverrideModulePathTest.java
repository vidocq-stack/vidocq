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
package io.vidocq.jakartaee.vauban.moduleit;

import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An instance override behind the client proxy the processor generated at compile time
 * ({@code Collaborator_ClientProxy}), not one the container generates at start. Module path, no opens.
 */
@DisplayName("Instance overrides behind a compile-time client proxy, module path")
class InstanceOverrideModulePathTest {

    /** A subclass the proxy's delegate cast accepts. */
    static final class FakeCollaborator extends Collaborator {
        @Override
        public String hello() {
            return "fake hello";
        }
    }

    @Test
    @DisplayName("the generated proxy reaches the override, then the bean again")
    void theGeneratedProxyReachesTheOverride() {
        try (var container = VaubanContainer.builder().addBeanClass(Collaborator.class).instanceOverrides(true)
                .build()) {
            BeanManager beanManager = container.getBeanManager();
            Bean<?> bean = beanManager.resolve(beanManager.getBeans(Collaborator.class));
            Collaborator proxy = container.select(Collaborator.class);
            InstanceOverrides overrides = (InstanceOverrides) beanManager;
            assertTrue(proxy.getClass().getName().endsWith("_ClientProxy"), proxy.getClass().getName());

            assertEquals(List.of(Collaborator.class), overrides.overridableTypes(bean));
            try (var _ = overrides.override(bean, new FakeCollaborator())) {
                assertEquals("fake hello", proxy.hello());
            }
            assertEquals("hello", proxy.hello());
        }
    }
}
