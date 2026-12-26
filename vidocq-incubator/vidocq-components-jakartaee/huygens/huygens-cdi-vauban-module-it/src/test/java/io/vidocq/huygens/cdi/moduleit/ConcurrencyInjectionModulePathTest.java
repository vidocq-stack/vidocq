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
package io.vidocq.huygens.cdi.moduleit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.cdi.vauban.HuygensCdiExtension;
import io.vidocq.vauban.core.container.VaubanContainer;
import org.junit.jupiter.api.Test;

/**
 * The default managed resources injection for an application on the module path whose beans
 * were processed at build time: the injection points must reach the synthetic beans although
 * no package is opened to the container.
 */
class ConcurrencyInjectionModulePathTest {

    @Test
    void applicationBeanInjectsTheDefaultResourcesOnTheModulePath() throws Exception {
        assertTrue(ConcurrencyDesk.class.getModule().isNamed(), "the test must run on the module path");
        assertFalse(ConcurrencyDesk.class.getModule().isOpen(ConcurrencyDesk.class.getPackageName(),
                VaubanContainer.class.getModule()), "nothing is opened to the container");

        var builder = VaubanContainer.builder().addBeanClass(HuygensCdiExtension.class);
        try (var container = builder.addBeanClass(ConcurrencyDesk.class).build()) {
            var desk = container.select(ConcurrencyDesk.class);

            assertTrue(desk.allInjected(),
                    "ManagedExecutorService, ManagedScheduledExecutorService, ContextService, ManagedThreadFactory");
            assertEquals("modular", desk.runTask(), "the injected executor answers");
            assertEquals("later", desk.runScheduled(), "the injected scheduled executor answers");
            assertTrue(desk.createsPlatformManageableThreads(),
                    "the injected default thread factory creates platform ManageableThreads (D4 revised 2026-12-25)");
        }
    }
}
