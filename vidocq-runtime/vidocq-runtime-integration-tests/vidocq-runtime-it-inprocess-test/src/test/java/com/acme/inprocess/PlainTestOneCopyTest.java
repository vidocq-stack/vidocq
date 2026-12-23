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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A test without the annotation that boots Vidocq itself loads the application's classes through the context class
 * loader, as the container loads the classes of its bean list: it gets the copies of the class path, the same as its
 * own, not a second copy from the layer of a {@code @VidocqTest} class of the module (BUG-20261223-42).
 */
class PlainTestOneCopyTest {

    @Test
    void theContextLoaderGivesAPlainTestTheClassPathCopyOfAVidocqTestClass() throws ClassNotFoundException {
        String name = InjectionTest.class.getName();
        Class<?> own = Class.forName(name, false, getClass().getClassLoader());

        Class<?> context = Class.forName(name, false, Thread.currentThread().getContextClassLoader());

        assertSame(own, context, () -> context.getClassLoader() + " / " + context.getModule());
    }

    @Test
    void theContextLoaderGivesAPlainTestTheClassPathCopyOfAnApplicationClass() throws ClassNotFoundException {
        Class<?> context = Class.forName(GreetingService.class.getName(), false,
                Thread.currentThread().getContextClassLoader());

        assertSame(GreetingService.class, context);
    }
}
