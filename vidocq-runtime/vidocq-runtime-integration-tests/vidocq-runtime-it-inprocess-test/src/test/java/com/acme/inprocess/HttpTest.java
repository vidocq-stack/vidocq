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
import io.vidocq.runtime.junit.VidocqUrl;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-process application answers over HTTP, on a port of its own: the parameters of before keep working. */
@VidocqTest
class HttpTest {

    @Test
    void theApplicationAnswersOverHttp(VidocqApplication application) {
        var response = application.get("/api/greeting");

        assertEquals(200, response.status(), application.log());
        assertEquals("hello", response.body());
    }

    @Test
    void theUrlIsTheBoundPortNotTheConfiguredOne(@VidocqUrl URI url, VidocqApplication application) {
        assertNotEquals(8080, url.getPort());
        assertEquals("127.0.0.1", url.getHost());
        assertEquals(application.url(), url);
    }

    @Test
    void theLogHoldsWhatTheApplicationLogged(VidocqApplication application) {
        assertTrue(application.log().contains("Vidocq"), application.log());
    }
}
