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
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.ServiceLoader;
import java.util.spi.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * While a {@code @VidocqTest} class runs, what loads through the context class loader gets the copies of its
 * application layer, the ones of the test class: the layer, not the session's façade, is the context class loader
 * (BUG-20261223-42).
 */
@VidocqTest
class VidocqTestContextCopyTest {

    @Test
    void theContextLoaderGivesTheLayerCopyOfAnApplicationClass() throws ClassNotFoundException {
        Class<?> own = Class.forName(GreetingService.class.getName(), false, getClass().getClassLoader());

        Class<?> context = Class.forName(GreetingService.class.getName(), true,
                Thread.currentThread().getContextClassLoader());

        assertSame(own, context);
        assertSame(getClass().getModule(), context.getModule());
    }

    @Test
    void theContextLoaderGivesTheLayerCopyOfATestClassAndOfAProvider() throws ClassNotFoundException {
        assertSame(getClass(), Class.forName(getClass().getName(), false,
                Thread.currentThread().getContextClassLoader()));
        List<Class<?>> tools = ServiceLoader.load(ToolProvider.class).stream()
                .<Class<?>>map(ServiceLoader.Provider::type)
                .filter(type -> type.getName().equals(DemoTool.class.getName()))
                .toList();
        assertEquals(1, tools.size(), tools::toString);
        assertSame(getClass().getModule(), tools.getFirst().getModule());
    }
}
