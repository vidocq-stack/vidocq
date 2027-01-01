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
package io.vidocq.runtime.it.noether.xml;

import io.vidocq.runtime.junit.VidocqApplication;
import io.vidocq.runtime.junit.VidocqTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The unit the application's {@code META-INF/persistence.xml} declares starts under {@code @VidocqTest}, as in the
 * packaged application. The test JVM listed that file twice, from {@code target/classes} and from the copy of the test
 * layer, and the class failed at start with {@code Persistence unit default is declared 2 times}
 * (BUG-20261223-01).
 */
@VidocqTest
class PersistenceXmlInProcessTest {

    @Inject
    Shelf shelf;

    @Test
    void theUnitIsDeclaredOnceAndManagesTheEntity(VidocqApplication application) {
        assertEquals(List.of("Book"), shelf.entities(), application.log());
        assertTrue(application.log().contains("1 persistence unit, 1 entity"), application.log());
    }

    @Test
    void aBookIsStoredAndFoundAgain() {
        shelf.store(new Book("978-2-07-036822-8", "Les Misérables"));

        Book found = shelf.find("978-2-07-036822-8");

        assertNotNull(found);
        assertEquals("Les Misérables", found.getTitle());
    }
}
