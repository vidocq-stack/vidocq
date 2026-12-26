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

import io.vidocq.mansart.pool.PoolMetrics;
import io.vidocq.mansart.pool.core.MansartDataSource;
import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.VidocqUrl;
import jakarta.inject.Inject;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The database server is killed under a pool of {@value #MAX_SIZE}, then started again. Bounds: while it is down,
 * a request that needs it gets a 500 and the others are served; no connection stays lent out; once it is back, at most
 * one request per connection the pool held fails, and nothing of a transaction it interrupted was written.
 */
@ExtendWith(DatabaseServer.class)
@VidocqTest(properties = {"vidocq.pool.maxSize=3", "vidocq.pool.acquireTimeout=PT1M"})
class DatabaseGoneTest {

    private static final int MAX_SIZE = 3;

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
    void theApplicationServesAgainOnceTheDatabaseIsBack(@VidocqUrl URI application) throws Exception {
        assertEquals(200, Client.post(application, "/api/items/kept/before").status());
        fillThePool(application);
        assertEquals(MAX_SIZE, pool().idle());

        DatabaseServer.kill();

        for (int i = 0; i < 2 * MAX_SIZE; i++) {
            assertEquals(500, Client.get(application, "/api/items/kept").status());
            assertEquals(500, Client.post(application, "/api/items/lost-" + i + "/written").status());
        }
        assertEquals(200, Client.get(application, "/api/ping").status());
        assertNothingLent();

        DatabaseServer.start();

        assertServedWithin(application, MAX_SIZE);
        assertEquals("before", Client.get(application, "/api/items/kept").body());
        assertEquals("absent", Client.get(application, "/api/items/lost-0").body());
        fillThePool(application);
    }

    @Test
    void transactionsTheDatabaseLeavesBehindFailAndGiveTheirConnectionBack(@VidocqUrl URI application)
            throws Exception {
        Gate gate = Gate.arm();
        List<Client> writers = new ArrayList<>();
        for (int i = 0; i < MAX_SIZE; i++) {
            writers.add(Client.send(application, "POST", "/api/items/interrupted-" + i + "/written/held"));
        }
        gate.awaitArrivals(MAX_SIZE);

        DatabaseServer.kill();
        gate.open();

        for (Client writer : writers) {
            try (writer) {
                assertEquals(500, writer.response().status(), "the commit failed");
            }
        }
        assertNothingLent();

        DatabaseServer.start();

        assertServedWithin(application, MAX_SIZE);
        for (int i = 0; i < MAX_SIZE; i++) {
            assertEquals("absent", Client.get(application, "/api/items/interrupted-" + i).body());
        }
        fillThePool(application);
    }

    @Test
    void aStatementWaitingWhenTheDatabaseIsKilledFails(@VidocqUrl URI application) throws Exception {
        assertEquals(200, Client.post(application, "/api/items/locked/before").status());
        Gate gate = Gate.arm();
        try (Client holder = Client.send(application, "POST", "/api/items/locked/holder/held")) {
            gate.awaitArrivals(1);
            try (Client waiter = Client.send(application, "POST", "/api/items/locked/waiter")) {
                await("a session waiting for the row",
                        () -> "1".equals(Client.get(application, "/api/items/sessions/blocked").body()));

                DatabaseServer.kill();

                assertEquals(500, waiter.response().status());
            }
            gate.open();
            assertEquals(500, holder.response().status());
        }
        assertNothingLent();

        DatabaseServer.start();

        assertServedWithin(application, MAX_SIZE);
        assertEquals("before", Client.get(application, "/api/items/locked").body());
        assertEquals(200, Client.post(application, "/api/items/locked/after").status(), "the row is free");
    }

    private PoolMetrics pool() throws SQLException {
        return dataSource.unwrap(MansartDataSource.class).snapshot();
    }

    /** {@link #MAX_SIZE} transactions at once: every connection of the pool works and commits. */
    private void fillThePool(URI application) throws Exception {
        Gate gate = Gate.arm();
        List<Client> writers = new ArrayList<>();
        for (int i = 0; i < MAX_SIZE; i++) {
            writers.add(Client.send(application, "POST", "/api/items/filled-" + i + "/written/held"));
        }
        gate.awaitArrivals(MAX_SIZE);
        gate.open();
        for (Client writer : writers) {
            try (writer) {
                assertEquals(200, writer.response().status());
            }
        }
        assertNothingLent();
    }

    private void assertNothingLent() throws InterruptedException {
        await("every connection given back", () -> {
            try {
                return pool().active() == 0 && pool().waiting() == 0;
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void assertServedWithin(URI application, int failures) {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i <= failures; i++) {
            int status = Client.get(application, "/api/items/kept").status();
            statuses.add(status);
            if (status == 200) {
                break;
            }
        }
        assertEquals(200, statuses.getLast(), () -> "after the restart: " + statuses);
    }
}
