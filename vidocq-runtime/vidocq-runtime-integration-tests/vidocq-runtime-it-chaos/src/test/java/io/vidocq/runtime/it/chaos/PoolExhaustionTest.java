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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every connection of the pool taken (two of them, borrowers waiting a second at most). Bounds: a borrower is refused
 * with a 500, requests that need no database are served, and no connection is lost: after each fault, none is lent
 * out and the pool lends {@value #MAX_SIZE} at once again.
 */
@VidocqTest
class PoolExhaustionTest {

    private static final int MAX_SIZE = 2;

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
    void borrowersAreRefusedWhileEveryConnectionIsTakenAndOtherRequestsAreServed(@VidocqUrl URI application)
            throws Exception {
        Gate gate = Gate.arm();
        List<Client> holders = holdEveryConnection(application, gate);
        long refusedBefore = pool().totalTimeouts();

        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Client.Response>> borrowers = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String name = "refused-" + i;
                borrowers.add(clients.submit(() -> Client.get(application, "/api/items/" + name)));
                borrowers.add(clients.submit(() -> Client.post(application, "/api/items/" + name + "/written")));
            }

            assertEquals(200, Client.get(application, "/api/ping").status());
            for (Future<Client.Response> borrower : borrowers) {
                assertEquals(500, borrower.get().status());
            }
        }
        assertEquals(20, pool().totalTimeouts() - refusedBefore, "each was refused by the pool");
        assertEquals(MAX_SIZE, pool().active());

        gate.open();
        assertAnswered(holders);
        assertEveryConnectionIsBack();
        assertEquals("absent", Client.get(application, "/api/items/refused-0").body(), "nothing was written");
        assertEquals(200, Client.post(application, "/api/items/after-exhaustion/written").status());
        assertEquals("written", Client.get(application, "/api/items/after-exhaustion").body());
    }

    @Test
    void aTransactionThatFailsGivesItsConnectionBack(@VidocqUrl URI application) throws Exception {
        for (int i = 0; i < 5 * MAX_SIZE; i++) {
            assertEquals(500, Client.post(application, "/api/items/failing-" + i + "/written/failing").status());
        }

        assertEveryConnectionIsBack();
        assertEquals("absent", Client.get(application, "/api/items/failing-0").body(), "rolled back");
        assertEveryConnectionCanBeTaken(application);
    }

    @Test
    void aClientThatGoesAwayWhileItsRequestHoldsAConnectionDoesNotKeepIt(@VidocqUrl URI application)
            throws Exception {
        Gate gate = Gate.arm();
        List<Client> holders = holdEveryConnection(application, gate);

        holders.forEach(Client::reset);
        gate.open();

        assertEveryConnectionIsBack();
        assertEveryConnectionCanBeTaken(application);
    }

    @Test
    void aClientThatGoesAwayBeforeTheCommitLeavesNoConnectionAndNoOpenTransaction(@VidocqUrl URI application)
            throws Exception {
        Gate gate = Gate.arm();
        List<Client> writers = new ArrayList<>();
        for (int i = 0; i < MAX_SIZE; i++) {
            writers.add(Client.send(application, "POST", "/api/items/gone-" + i + "/written/held"));
        }
        gate.awaitArrivals(MAX_SIZE);

        writers.forEach(Client::reset);
        gate.open();

        assertEveryConnectionIsBack();
        for (int i = 0; i < MAX_SIZE; i++) {
            // The request was complete: its transaction ends as if the client were still there.
            assertEquals("written", Client.get(application, "/api/items/gone-" + i).body());
            assertEquals(200, Client.post(application, "/api/items/gone-" + i + "/again").status(), "no lock left");
        }
        assertEveryConnectionCanBeTaken(application);
    }

    private PoolMetrics pool() throws SQLException {
        return dataSource.unwrap(MansartDataSource.class).snapshot();
    }

    private static List<Client> holdEveryConnection(URI application, Gate gate) throws InterruptedException {
        List<Client> holders = new ArrayList<>();
        for (int i = 0; i < MAX_SIZE; i++) {
            holders.add(Client.send(application, "GET", "/api/items/holder-" + i + "/held"));
        }
        gate.awaitArrivals(MAX_SIZE);
        return holders;
    }

    private void assertEveryConnectionIsBack() throws InterruptedException {
        await("every connection given back, no borrower waiting", () -> {
            try {
                return pool().active() == 0 && pool().waiting() == 0;
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private void assertEveryConnectionCanBeTaken(URI application)
            throws InterruptedException, ExecutionException, SQLException {
        Gate gate = Gate.arm();
        List<Client> holders = holdEveryConnection(application, gate);
        assertEquals(MAX_SIZE, pool().active());
        gate.open();
        assertAnswered(holders);
        assertEveryConnectionIsBack();
    }

    private static void assertAnswered(List<Client> clients) {
        for (Client client : clients) {
            try (client) {
                assertEquals(200, client.response().status());
            }
        }
    }
}
