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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session listener runs in this module's own test session (its services file is on the test class path): a test
 * here runs inside it.
 */
class VidocqTestSessionListenerTest {

    @Test
    void theListenerIsListedForTheClassPath() throws IOException {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("META-INF/services/org.junit.platform.launcher.LauncherSessionListener")) {
            String services = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(services.contains(VidocqTestSessionListener.class.getName()), services);
        }
    }

    @Test
    void theDiscoveryListenerIsListedForTheClassPath() throws IOException {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("META-INF/services/org.junit.platform.launcher.LauncherDiscoveryListener")) {
            String services = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(services.contains(VidocqTestDiscoveryListener.class.getName()), services);
        }
    }

    @Test
    void aTestRunsWithTheContextLoaderOfBeforeTheSessionAndTheOrderIsSet() {
        // the façade is the context class loader while JUnit discovers the classes only (BUG-20261223-42)
        assertFalse(Thread.currentThread().getContextClassLoader() instanceof TestLayerFacade);
        assertEquals(VidocqTestClassOrderer.class.getName(), System.getProperty(VidocqTestSessionListener.ORDER));
    }

    @Test
    void aSessionInsideASessionKeepsTheOuterOne() {
        ClassLoader outer = Thread.currentThread().getContextClassLoader();
        VidocqTestSessionListener listener = new VidocqTestSessionListener();

        listener.launcherSessionOpened(null);
        assertSame(outer, Thread.currentThread().getContextClassLoader());
        listener.launcherSessionClosed(null);

        assertSame(outer, Thread.currentThread().getContextClassLoader());
        assertEquals(VidocqTestClassOrderer.class.getName(), System.getProperty(VidocqTestSessionListener.ORDER));
    }
}
