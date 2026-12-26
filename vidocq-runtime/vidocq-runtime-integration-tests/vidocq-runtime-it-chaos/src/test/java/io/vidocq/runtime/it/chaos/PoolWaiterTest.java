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

import static io.vidocq.runtime.it.chaos.Client.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vidocq.mansart.pool.core.MansartDataSource;
import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.VidocqUrl;
import jakarta.inject.Inject;
import java.net.URI;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A borrower that waits for a connection, with more patience than the test needs. Bound: it is served with a 200 once
 * a connection comes back, and no borrower is left waiting.
 */
@VidocqTest(properties = "vidocq.pool.acquireTimeout=PT5M")
class PoolWaiterTest {

    @Inject
    DataSource dataSource;

    @BeforeEach
    void warmUp(@VidocqUrl URI application) {
        Client.warmUp(application);
    }

    @AfterEach
    void letEveryRequestGo() {
        Gate.arm().open();
    }

    @Test
    void aBorrowerIsServedOnceAConnectionComesBack(@VidocqUrl URI application) throws Exception {
        MansartDataSource pool = dataSource.unwrap(MansartDataSource.class);
        Gate gate = Gate.arm();
        try (Client first = Client.send(application, "GET", "/api/items/first/held");
             Client second = Client.send(application, "GET", "/api/items/second/held")) {
            gate.awaitArrivals(2);
            try (Client waiter = Client.send(application, "GET", "/api/items/waiter")) {
                await("a borrower waiting", () -> pool.snapshot().waiting() == 1);
                gate.open();

                assertEquals(200, waiter.response().status());
                assertEquals(200, first.response().status());
                assertEquals(200, second.response().status());
            }
        }
        await("every connection given back", () -> pool.snapshot().active() == 0);
        assertEquals(0, pool.snapshot().waiting());
    }
}
