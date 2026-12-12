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
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/** What {@code @InjectMock} leaves behind: after a test, passed or failed, the application calls the real bean. */
@VidocqTest
class InjectMockLifecycleTest {

    @Inject
    GreetingService service;

    @Test
    void afterAMockedTestTheRealBeanAnswers() {
        TestExecutionSummary result = run(InjectMockFixture.class);

        assertAll(() -> assertEquals(1, result.getTestsSucceededCount(), () -> failures(result)),
                () -> assertEquals("hello", service.greet()));
    }

    @Test
    void afterAFailedTestTheRealBeanAnswers() {
        TestExecutionSummary result = run(FailingMockedFixture.class);

        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), () -> failures(result)),
                () -> assertEquals("hello", service.greet()));
    }

    @Test
    void afterAFailedBeforeEachTheRealBeanAnswers() {
        TestExecutionSummary result = run(FailingBeforeEachFixture.class);

        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), () -> failures(result)),
                () -> assertEquals("hello", service.greet()));
    }

    @Test
    void aClassThatIsNotAVidocqTestIsRefused() {
        TestExecutionSummary result = run(PlainMockFixture.class);

        String message = failures(result);
        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), message),
                () -> assertTrue(message.contains("PlainMockFixture.greetings")
                        && message.contains("needs the in-process @VidocqTest"), message),
                () -> assertEquals("hello", service.greet()));
    }

    @Test
    void aRefusedFieldLeavesNoMockBehind() {
        TestExecutionSummary result = run(TwoMocksOfOneBeanFixture.class);

        String message = failures(result);
        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), message),
                () -> assertTrue(message.contains("already has an instance override"), message),
                () -> assertEquals("hello", service.greet()));
    }

    @Test
    void aDependentBeanIsRefusedWithItsField() {
        TestExecutionSummary result = run(DependentMockFixture.class);

        String message = failures(result);
        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), message),
                () -> assertTrue(message.contains("DependentMockFixture.stamp"), message),
                () -> assertTrue(message.contains("@Dependent"), message));
    }

    @Test
    void aTypeWithoutABeanIsRefusedWithItsField() {
        TestExecutionSummary result = run(NoBeanMockFixture.class);

        String message = failures(result);
        assertAll(() -> assertEquals(1, result.getTotalFailureCount(), message),
                () -> assertTrue(message.contains("NoBeanMockFixture.task: no bean has the type java.lang.Runnable"),
                        message));
    }

    private static TestExecutionSummary run(Class<?> fixture) {
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(fixture.getName())).build(), summary);
        return summary.getSummary();
    }

    private static String failures(TestExecutionSummary result) {
        StringBuilder text = new StringBuilder();
        result.getFailures().forEach(failure -> text.append(failure.getException()).append('\n'));
        return text.toString();
    }
}
