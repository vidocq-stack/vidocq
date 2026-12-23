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

import io.vidocq.runtime.junit.EarlyTestLayer;
import java.util.ArrayList;
import java.util.List;
import org.junit.platform.commons.support.ReflectionSupport;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.MethodSelector;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

/**
 * Runs test methods the way IntelliJ IDEA 2026.3's <em>Rerun Failed Tests</em> does on JUnit 6 (BUG-20261223-50):
 * it reads {@code Class,method(parameter types)} lines, makes a {@code selectMethod} of each, and checks that each
 * method exists ({@code JUnit6TestRunnerHelper.loadMethodByReflection}) before any launcher session opens. That check
 * calls {@link MethodSelector#getParameterTypes()}, which loads the class through the context class loader of that
 * moment and keeps it in the selector, which JUnit then executes.
 *
 * <p>The first argument is {@code early} to call {@link EarlyTestLayer#install()} first, as the test agent of the
 * Vidocq IntelliJ plugin does from its {@code premain}, or {@code late} not to. The others are the methods, as
 * {@code Class#method(parameter types)}. Prints {@code found=… succeeded=… failed=…}, then the failures.
 */
public final class RerunFailedRunner {

    private RerunFailedRunner() {
    }

    public static void main(String[] arguments) throws ClassNotFoundException {
        if ("early".equals(arguments[0])) {
            EarlyTestLayer.install();
        }
        List<DiscoverySelector> selectors = new ArrayList<>();
        for (int i = 1; i < arguments.length; i++) {
            MethodSelector selector = selectMethod(arguments[i]);
            // JUnit6TestRunnerHelper.loadMethodByReflection, while IntelliJ builds the request
            Class<?> type = Class.forName(selector.getClassName());
            if (ReflectionSupport.findMethod(type, selector.getMethodName(), selector.getParameterTypes()).isEmpty()) {
                throw new IllegalStateException("No method " + arguments[i]);
            }
            selectors.add(selector);
        }
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request().selectors(selectors).build(),
                listener);
        TestExecutionSummary summary = listener.getSummary();
        System.out.println("found=" + summary.getTestsFoundCount() + " succeeded="
                + summary.getTestsSucceededCount() + " failed=" + summary.getTotalFailureCount());
        summary.getFailures().forEach(failure -> System.out.println("FAILURE "
                + failure.getTestIdentifier().getDisplayName() + ": " + failure.getException()));
        System.exit(summary.getTotalFailureCount() == 0 ? 0 : 1);
    }
}
