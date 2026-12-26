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
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.VidocqUrl;
import java.net.URI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * As many connections as {@code vidocq.http.max-connections} allows, busy or silent. Bound: the next client is not
 * handled while they last, and is served once one of them ends; round after round, no slot is lost.
 */
@VidocqTest(properties = "vidocq.http.max-connections=3")
class ConnectionLimitTest {

    @BeforeEach
    void warmUp(@VidocqUrl URI application) {
        Client.warmUp(application);
    }

    @AfterEach
    void letEveryRequestGo() {
        Gate.arm().open();
    }

    @Test
    void aClientBeyondTheLimitIsServedOnceAConnectionEnds(@VidocqUrl URI application) throws Exception {
        for (int round = 0; round < 3; round++) {
            Gate gate = Gate.arm();
            try (Client first = Client.send(application, "GET", "/api/ping/held");
                 Client second = Client.send(application, "GET", "/api/ping/held");
                 Client silent = Client.connect(application)) {
                gate.awaitArrivals(2);

                try (Client beyond = Client.send(application, "GET", "/api/ping/held")) {
                    assertFalse(gate.arrivesWithin(500), "the client beyond the limit has no handler");

                    silent.close();

                    gate.awaitArrivals(1);
                    gate.open();
                    assertEquals(200, beyond.response().status());
                }
                assertEquals(200, first.response().status());
                assertEquals(200, second.response().status());
            }
        }
    }
}
