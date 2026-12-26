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

import io.vidocq.runtime.junit.VidocqTest;
import io.vidocq.runtime.junit.VidocqUrl;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * As many connections from one address as {@code vidocq.http.max-connections-per-address} allows. Bound: the next one
 * is ended without an answer, those in place are served, and round after round the address gets its slots back.
 */
@VidocqTest(properties = "vidocq.http.max-connections-per-address=2")
class ConnectionLimitPerAddressTest {

    @AfterEach
    void letEveryRequestGo() {
        Gate.arm().open();
    }

    @Test
    void aConnectionBeyondTheLimitOfItsAddressIsEndedAtOnce(@VidocqUrl URI application) throws Exception {
        try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 3; round++) {
                Gate gate = Gate.arm();
                Held first = hold(application, gate, readers);
                Held second = hold(application, gate, readers);
                try (Client beyond = Client.connect(application)) {
                    assertEquals(-1, beyond.response().status(), "ended, without an answer");
                }

                gate.open();

                for (Held held : List.of(first, second)) {
                    try (Client client = held.client()) {
                        assertEquals(200, held.answer().get().status());
                    }
                }
            }
        }
    }

    private record Held(Client client, Future<Client.Response> answer) {
    }

    /**
     * A request standing at the gate. The server counts a connection out just after it closed it, so a request that
     * follows one too closely is ended: it is sent again.
     */
    private static Held hold(URI application, Gate gate, ExecutorService readers) throws InterruptedException {
        AtomicReference<Held> held = new AtomicReference<>();
        await("a request at the gate", () -> {
            Client client = Client.send(application, "GET", "/api/ping/held");
            Future<Client.Response> answer = readers.submit(client::response);
            while (!answer.isDone()) {
                if (gate.uncounted() > 0) {
                    held.set(new Held(client, answer));
                    return true;
                }
                Thread.onSpinWait();
            }
            client.close();
            return false;
        });
        gate.awaitArrivals(1);
        return held.get();
    }
}
