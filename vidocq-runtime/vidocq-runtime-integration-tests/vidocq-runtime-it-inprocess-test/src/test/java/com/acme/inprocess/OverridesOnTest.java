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
package com.acme.inprocess;

import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** The in-process {@code @VidocqTest} starts its application with instance overrides allowed. */
@VidocqTest
class OverridesOnTest {

    @Inject
    BeanManager beanManager;

    @Test
    void theApplicationAllowsInstanceOverrides() {
        InstanceOverrides overrides = assertInstanceOf(InstanceOverrides.class, beanManager);
        Bean<?> bean = beanManager.resolve(beanManager.getBeans(GreetingService.class));
        GreetingService fake = new GreetingService();

        assertDoesNotThrow(() -> overrides.override(bean, fake).close());
    }
}
