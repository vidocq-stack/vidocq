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
package io.vidocq.vauban.core.container;

import io.vidocq.vauban.api.InstanceOverrides;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Instance overrides - a test puts an instance behind the client proxies of a bean")
class InstanceOverridesTest {

    @ApplicationScoped
    public static class Clock {
        public long now() {
            return 42L;
        }
    }

    public static class StoppedClock extends Clock {
        @Override
        public long now() {
            return 7L;
        }
    }

    @Test
    void theBeanManagerOffersOverrides() {
        try (var container = start(false)) {
            assertInstanceOf(InstanceOverrides.class, container.getBeanManager());
        }
    }

    @Test
    void overridesAreOffByDefault() {
        try (var container = VaubanContainer.builder().addBeanClass(Clock.class).build()) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> overrides(container.getBeanManager()).override(bean(container.getBeanManager(), Clock.class),
                            new StoppedClock()));

            assertTrue(failure.getMessage().contains("instanceOverrides"), failure.getMessage());
        }
    }

    @Test
    void theInitializerPropertyTurnsThemOn() {
        try (var se = new VaubanSeContainerInitializer().disableDiscovery().addBeanClasses(Clock.class)
                .addProperty(VaubanSeContainerInitializer.INSTANCE_OVERRIDES, true).initialize()) {
            BeanManager beanManager = se.getBeanManager();

            assertDoesNotThrow(() -> overrides(beanManager).override(bean(beanManager, Clock.class), new StoppedClock())
                    .close());
        }
    }

    static VaubanContainer start(boolean overrides, Class<?>... beans) {
        var builder = VaubanContainer.builder().addBeanClass(Clock.class).instanceOverrides(overrides);
        for (Class<?> bean : beans) {
            builder.addBeanClass(bean);
        }
        return builder.build();
    }

    static InstanceOverrides overrides(BeanManager beanManager) {
        return (InstanceOverrides) beanManager;
    }

    static Bean<?> bean(BeanManager beanManager, Class<?> type) {
        return beanManager.resolve(beanManager.getBeans(type));
    }
}
