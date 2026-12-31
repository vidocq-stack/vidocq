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
package io.vidocq.jakartaee.foy.internal.container;

import io.vidocq.jakartaee.foy.internal.HeldMonitor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The application receives the very {@code ServletContext} ({@code getServletContext()}), so a {@code synchronized}
 * block of its own on it must not stall the container, which creates its component factory lazily under a lock.
 */
class ServletContextMonitorTest {

    @Test
    void theComponentFactoryIsCreatedWhileTheApplicationHoldsTheContext() throws Exception {
        var context = new VidocqServletContext("/");
        try (var _ = HeldMonitor.on(context)) {
            HeldMonitor.within("the creation of the component factory", () -> {
                var factory = context.componentFactory();
                assertNotNull(factory);
                assertSame(factory, context.componentFactory(), "created once");
            });
        }
    }
}
