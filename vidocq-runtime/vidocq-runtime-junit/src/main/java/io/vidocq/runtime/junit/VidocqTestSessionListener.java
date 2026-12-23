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
 * Opens and closes the in-process {@code @VidocqTest} support of a JUnit session: opens the façade class loader
 * through which JUnit loads the test classes while it discovers them ({@link VidocqTestDiscoveryListener}), and at the
 * end stops the running application. The layers outlive the
 * session: the next one over the same class loader takes them, for the classes an earlier session discovered (Eclipse's
 * runner discovers and executes in two sessions, BUG-20261222-22). A session opened inside another (a test that runs
 * JUnit itself) reuses the outer one's.
 *
 * <p>Sets {@value #ORDER} to {@link VidocqTestClassOrderer} when neither a system property nor
 * {@code junit-platform.properties} sets it, so that each configuration starts once.</p>
 *
 * <p>First of all, it reads the {@linkplain DevSecrets dev services' secrets} of a {@code vidocq:dev} or
 * {@code vidocq:test} run into the system properties.</p>
 */
public final class VidocqTestSessionListener implements LauncherSessionListener {

    static final String ORDER = "junit.jupiter.testclass.order.default";
    static final String PARALLEL = "junit.jupiter.execution.parallel.enabled";

    private static int depth;
    private static ClassLoader before;
    private static boolean orderSet;

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        open();
    }

    @Override
    public void launcherSessionClosed(LauncherSession session) {
        close();
    }

    private static synchronized void open() {
        if (depth++ > 0) {
            return;
        }
        DevSecrets.load(System.getProperties());
        // the façade becomes the context class loader for each discovery only: VidocqTestDiscoveryListener; its
        // parent is the context class loader of before the session, or of before EarlyTestLayer (BUG-20261223-50)
        before = InProcessApplications.open(Thread.currentThread().getContextClassLoader()).getParent();
        warnIfParallel(before);
        if (System.getProperty(ORDER) == null && !setInPlatformProperties(before)) {
            System.setProperty(ORDER, VidocqTestClassOrderer.class.getName());
            orderSet = true;
        }
    }

    private static synchronized void close() {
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

    /** Whether the run asks JUnit to execute in parallel, by a system property or {@code junit-platform.properties}. */
    static void warnIfParallel(ClassLoader loader) {
        if (parallelRequested(loader)) {
            System.getLogger(VidocqTestSessionListener.class.getName()).log(System.Logger.Level.WARNING,
                    "{0} is on: the test classes of @VidocqTest do not run in parallel; one configuration starts"
                            + " while another still runs its tests.", PARALLEL);
        }
    }

    static boolean parallelRequested(ClassLoader loader) {
        return "true".equalsIgnoreCase(System.getProperty(PARALLEL))
                || "true".equalsIgnoreCase(platformProperty(loader, PARALLEL));
    }

    private static boolean setInPlatformProperties(ClassLoader loader) {
        return platformProperty(loader, ORDER) != null;
    }

    private static String platformProperty(ClassLoader loader, String key) {
        try (InputStream in = loader == null ? null : loader.getResourceAsStream("junit-platform.properties")) {
            if (in == null) {
                return null;
            }
            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty(key);
        } catch (IOException _) {
            return null;
        }
    }
}
