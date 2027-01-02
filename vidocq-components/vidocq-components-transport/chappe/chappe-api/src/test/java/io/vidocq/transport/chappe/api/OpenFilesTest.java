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
package io.vidocq.transport.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.Semaphore;

import org.junit.jupiter.api.Test;

/** {@link OpenFiles}: the places a server holds open files in, and how several counts combine. */
class OpenFilesTest {

    @Test
    void anUnlimitedCountAlwaysHasAPlace() {
        OpenFiles files = OpenFiles.unlimited();

        for (int i = 0; i < 10_000; i++) assertNotNull(files.tryAcquire());
        assertSame(OpenFiles.unlimited(), OpenFiles.limited(-1));
        assertSame(files, files.and(OpenFiles.unlimited()));
    }

    @Test
    void aLimitedCountGivesItsPlacesAndTakesThemBackWhenTheyAreClosed() {
        OpenFiles files = OpenFiles.limited(2);

        var first = files.tryAcquire();
        var second = files.tryAcquire();

        assertNotNull(first);
        assertNotNull(second);
        assertNull(files.tryAcquire(), "no third place");
        first.close();
        assertNotNull(files.tryAcquire(), "a place closed is free again");
    }

    @Test
    void aPlaceIsGivenBackOnceHoweverOftenItIsClosed() {
        var permits = new Semaphore(1);
        OpenFiles files = OpenFiles.of(permits);
        var place = files.tryAcquire();

        place.close();
        place.close();

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void noPlacesIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> OpenFiles.limited(0));
    }

    @Test
    void aFileCountedInTwoCountsTakesAPlaceInEachOrNone() {
        var connection = new Semaphore(2);
        var server = new Semaphore(1);
        OpenFiles both = OpenFiles.of(connection).and(OpenFiles.of(server));

        var first = both.tryAcquire();

        assertNotNull(first);
        assertEquals(1, connection.availablePermits());
        assertEquals(0, server.availablePermits());
        assertNull(both.tryAcquire(), "the server has none free");
        assertEquals(1, connection.availablePermits(), "the place taken in the connection is given back");
        first.close();
        assertEquals(2, connection.availablePermits());
        assertEquals(1, server.availablePermits());
    }

    @Test
    void aFileIsRefusedWhenTheFirstCountIsFullAndTheSecondIsNotTouched() {
        var connection = new Semaphore(0);
        var server = new Semaphore(1);
        OpenFiles both = OpenFiles.of(connection).and(OpenFiles.of(server));

        assertNull(both.tryAcquire());

        assertEquals(1, server.availablePermits());
    }

    @Test
    void combiningWithAnUnlimitedCountIsTheOtherCount() {
        OpenFiles limited = OpenFiles.limited(1);

        assertSame(limited, limited.and(OpenFiles.unlimited()));
        assertSame(limited, OpenFiles.unlimited().and(limited));
    }
}
