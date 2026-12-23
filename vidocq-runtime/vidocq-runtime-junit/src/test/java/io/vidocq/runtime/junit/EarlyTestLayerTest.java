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
package io.vidocq.runtime.junit;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hook the test agents of the IDEs call by name, from their {@code premain} (BUG-20261223-50). */
class EarlyTestLayerTest {

    @Test
    void theAgentsFindTheHookByItsName() throws ReflectiveOperationException {
        Method install = Class.forName("io.vidocq.runtime.junit.EarlyTestLayer").getMethod("install");

        assertTrue(Modifier.isStatic(install.getModifiers()));
        assertEquals(void.class, install.getReturnType());
        assertTrue(EarlyTestLayer.class.getModule().isExported(EarlyTestLayer.class.getPackageName()));
    }

    @Test
    void beforeAnySessionTheContextClassLoaderIsTheFacadeTheFirstSessionTakes() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        InProcessApplications.close();
        try {
            EarlyTestLayer.install();

            ClassLoader early = Thread.currentThread().getContextClassLoader();
            assertInstanceOf(TestLayerFacade.class, early);
            assertSame(context, early.getParent());
            assertSame(early, InProcessApplications.open(early));
            assertSame(context, Thread.currentThread().getContextClassLoader());
        } finally {
            InProcessApplications.close();
            Thread.currentThread().setContextClassLoader(context);
        }
    }

    @Test
    void duringASessionTheHookChangesNothing() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        InProcessApplications.open(context);
        try {
            EarlyTestLayer.install();

            assertSame(context, Thread.currentThread().getContextClassLoader());
        } finally {
            InProcessApplications.close();
            Thread.currentThread().setContextClassLoader(context);
        }
    }
}
