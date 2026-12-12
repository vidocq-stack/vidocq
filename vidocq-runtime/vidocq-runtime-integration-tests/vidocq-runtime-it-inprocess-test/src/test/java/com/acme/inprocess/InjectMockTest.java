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

import io.vidocq.runtime.junit.VidocqApplication;
import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.mockito.InjectMock;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/** {@code @InjectMock}: the field holds a mock, and the application calls it through its client proxies. */
@VidocqTest
class InjectMockTest {

    @InjectMock
    GreetingService greetings;

    @InjectMock
    Forecast forecast;

    @InjectMock
    Visitor visitor;

    @Inject
    GreetingService injected;

    @Inject
    Forecast injectedForecast;

    @Test
    void theFieldHoldsAMock() {
        assertTrue(mockingDetails(greetings).isMock());
    }

    @Test
    void theApplicationCallsTheMock(VidocqApplication application) {
        when(greetings.greet()).thenReturn("mocked");

        var response = application.get("/api/greeting");

        assertEquals(200, response.status(), application.log());
        assertEquals("mocked", response.body());
    }

    @Test
    void anInjectedFieldOfTheTestCallsTheMock() {
        when(greetings.greet()).thenReturn("mocked");

        assertEquals("mocked", injected.greet());
    }

    @Test
    void aProducedInterfaceIsMocked() {
        when(forecast.today()).thenReturn("rain");

        assertEquals("rain", injectedForecast.today());
    }

    @Test
    void aRequestScopedBeanIsMockedInTheRequestsOfTheApplication(VidocqApplication application) {
        when(visitor.name()).thenReturn("Ada");

        assertEquals("Ada", application.get("/api/greeting/visitor").body(), application.log());
    }
}
