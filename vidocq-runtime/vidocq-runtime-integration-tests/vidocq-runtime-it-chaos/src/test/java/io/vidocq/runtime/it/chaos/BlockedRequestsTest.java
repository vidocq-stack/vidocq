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
package io.vidocq.runtime.it.chaos;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.VidocqUrl;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Many requests blocked at once, far more than the processors. Bound: each one gets its handler (no pool of threads
 * to fill), another request is still served, and each blocked one is answered once let go.
 */
@VidocqTest
class BlockedRequestsTest {

    @BeforeEach
    void warmUp(@VidocqUrl URI application) {
        Client.warmUp(application);
    }

    @AfterEach
    void letEveryRequestGo() {
        Gate.arm().open();
    }

    @Test
    void moreBlockedRequestsThanProcessorsAreAllRunning(@VidocqUrl URI application) throws Exception {
        int requests = Math.max(256, 16 * Runtime.getRuntime().availableProcessors());
        Gate gate = Gate.arm();
        List<Client> blocked = new ArrayList<>();
        try {
            for (int i = 0; i < requests; i++) {
                blocked.add(Client.send(application, "GET", "/api/ping/held"));
            }
            gate.awaitArrivals(requests);

            assertEquals(200, Client.get(application, "/api/ping").status());
            assertEquals(200, Client.get(application, "/api/items/while-blocked").status());

            gate.open();
            for (Client client : blocked) {
                assertEquals(200, client.response().status());
            }
        } finally {
            blocked.forEach(Client::close);
        }
    }
}
