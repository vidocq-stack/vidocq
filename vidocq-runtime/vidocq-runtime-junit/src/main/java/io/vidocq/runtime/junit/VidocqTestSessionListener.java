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

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Opens and closes the in-process {@code @VidocqTest} support of a JUnit session: installs the façade class loader
 * through which JUnit loads the test classes, and at the end stops the running application and closes the layers.
 * A session opened inside another (a test that runs JUnit itself) reuses the outer one's.
 *
 * <p>Sets {@value #ORDER} to {@link VidocqTestClassOrderer} when neither a system property nor
 * {@code junit-platform.properties} sets it, so that each configuration starts once.</p>
 */
public final class VidocqTestSessionListener implements LauncherSessionListener {

    static final String ORDER = "junit.jupiter.testclass.order.default";

    private static int depth;
    private static ClassLoader before;
    private static boolean orderSet;

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        synchronized (VidocqTestSessionListener.class) {
            if (depth++ > 0) {
                return;
            }
            Thread thread = Thread.currentThread();
            before = thread.getContextClassLoader();
            TestLayerFacade facade = new TestLayerFacade(before);
            InProcessApplications.open(facade);
            thread.setContextClassLoader(facade);
            if (System.getProperty(ORDER) == null && !setInPlatformProperties(before)) {
                System.setProperty(ORDER, VidocqTestClassOrderer.class.getName());
                orderSet = true;
            }
        }
    }

    @Override
    public void launcherSessionClosed(LauncherSession session) {
        synchronized (VidocqTestSessionListener.class) {
            if (--depth > 0) {
                return;
            }
            try {
                InProcessApplications.close();
            } finally {
                Thread.currentThread().setContextClassLoader(before);
                before = null;
                if (orderSet) {
                    System.clearProperty(ORDER);
                    orderSet = false;
                }
            }
        }
    }

    private static boolean setInPlatformProperties(ClassLoader loader) {
        try (InputStream in = loader == null ? null : loader.getResourceAsStream("junit-platform.properties")) {
            if (in == null) {
                return false;
            }
            Properties properties = new Properties();
            properties.load(in);
            return properties.containsKey(ORDER);
        } catch (IOException _) {
            return false;
        }
    }
}
