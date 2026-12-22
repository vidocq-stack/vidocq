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

import java.util.ArrayList;
import java.util.List;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherExecutionRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Runs test classes the way Eclipse's JUnit runner does: a launcher of {@link LauncherFactory#create()}, which opens a
 * launcher session for each call, discovers every class first, then executes each test plan. The discovery and the
 * execution of a class therefore happen in two sessions. Prints one line per class: {@code <class> found=… succeeded=…
 * failed=…}, then the failures.
 */
public final class SessionPerRequestRunner {

    private SessionPerRequestRunner() {
    }

    public static void main(String[] classNames) {
        Launcher launcher = LauncherFactory.create();
        List<TestPlan> plans = new ArrayList<>();
        for (String className : classNames) {
            plans.add(launcher.discover(LauncherDiscoveryRequestBuilder.request()
                    .selectors(selectClass(className)).build()));
        }
        long failed = 0;
        for (int i = 0; i < plans.size(); i++) {
            SummaryGeneratingListener listener = new SummaryGeneratingListener();
            launcher.execute(LauncherExecutionRequestBuilder.request(plans.get(i)).listeners(listener).build());
            TestExecutionSummary summary = listener.getSummary();
            System.out.println(classNames[i] + " found=" + summary.getTestsFoundCount()
                    + " succeeded=" + summary.getTestsSucceededCount() + " failed=" + summary.getTotalFailureCount());
            summary.getFailures().forEach(failure -> System.out.println("FAILURE "
                    + failure.getTestIdentifier().getDisplayName() + ": " + failure.getException()));
            failed += summary.getTotalFailureCount();
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
