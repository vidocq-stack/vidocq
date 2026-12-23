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

/**
 * The hook of a test agent for a runner that loads the test classes before any JUnit launcher session opens.
 *
 * <p>An in-process {@code @VidocqTest} class must come from its application layer. The session listener of this jar
 * sets that up when a launcher session opens, and JUnit loads the classes it discovers through it. IntelliJ IDEA's
 * <em>Rerun Failed Tests</em> on JUnit 6 checks each method it reruns while it builds the request, before the
 * session: {@code MethodSelector.getParameterTypes()} loads the class through the context class loader of that
 * moment, the application class loader, and the selector keeps that class for JUnit (BUG-20261223-50).
 *
 * <p>Called from the {@code premain} of a Java agent, on the thread that then runs the main class, {@link #install()}
 * makes the class loader of the session the context class loader at once: a {@code @VidocqTest} class loaded before
 * the session comes from its layer, and the first session takes it from there. After that session's first discovery,
 * a test without the annotation sees the context class loader of before, as without this hook.
 *
 * <p>An agent calls it by name, by reflection, and does nothing when the class is absent, so that it works with any
 * version of this jar: {@code io.vidocq.runtime.junit.EarlyTestLayer}, {@code public static void install()}.
 */
public final class EarlyTestLayer {

    private EarlyTestLayer() {
    }

    /**
     * Makes the class loader of the test session the context class loader of the calling thread, before any session
     * opens. Nothing happens during a session, or after a first call.
     */
    public static void install() {
        InProcessApplications.installEarly(Thread.currentThread().getContextClassLoader());
    }
}
