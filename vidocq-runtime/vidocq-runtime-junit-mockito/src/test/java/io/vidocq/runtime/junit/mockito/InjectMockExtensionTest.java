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
package io.vidocq.runtime.junit.mockito;

import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/** What {@code @InjectMock} says when it cannot mock: the in-process applications are tested in the IT module. */
class InjectMockExtensionTest {

    @Test
    void withoutAnApplicationTheFailureNamesTheInProcessTest() {
        String message = failureOf(WithoutApplication.class);

        assertAll(() -> assertTrue(message.contains("@InjectMock WithoutApplication.service"), message),
                () -> assertTrue(message.contains("needs the in-process @VidocqTest"), message));
    }

    @Test
    void aStaticFieldIsRefused() {
        String message = failureOf(StaticField.class);

        assertTrue(message.contains("@InjectMock StaticField.service: the field must be neither static nor final"),
                message);
    }

    private static String failureOf(Class<?> fixture) {
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(fixture)).build(), summary);
        TestExecutionSummary result = summary.getSummary();
        assertEquals(1, result.getTotalFailureCount());
        return result.getFailures().getFirst().getException().getMessage();
    }

    static class WithoutApplication {

        @InjectMock
        Runnable service;

        @Test
        void neverRuns() {
            fail("no container in this JVM: the extension fails before the method");
        }
    }

    static class StaticField {

        @InjectMock
        static Runnable service;

        @Test
        void neverRuns() {
            fail("a static field is refused before the method");
        }
    }
}
