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
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Other properties, another start: in the same run, the classes without properties read "hello". */
@VidocqTest(properties = {"acme.greeting=bonjour", "vidocq.startup.report=detailed"})
class OtherConfigurationTest {

    @Inject
    @ConfigProperty(name = "acme.greeting")
    String greeting;

    @Inject
    GreetingService service;

    @Test
    void thePropertiesOfTheClassWin() {
        assertEquals("bonjour", greeting);
    }

    @Test
    void itIsAnotherStart() {
        assertNotEquals(System.getProperty("acme.shared.start", "none"), service.startId());
    }

    @Test
    void theStartLoadsTheExtensionsFrozenOverTheTestDeployment(VidocqApplication application) {
        assertTrue(application.log().contains("frozen at build"), application.log());
    }
}
