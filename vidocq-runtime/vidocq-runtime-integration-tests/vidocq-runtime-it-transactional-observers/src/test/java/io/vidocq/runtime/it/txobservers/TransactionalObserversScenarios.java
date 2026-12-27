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
package io.vidocq.runtime.it.txobservers;

import io.vidocq.runtime.junit.VidocqApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the observers of an order record, whatever the database (Vidocq/vidocq#1239). The classes that extend this one
 * give the database, and start the application in a JVM of its own, as {@code java -m} does: {@code @VidocqTest} does
 * not start one with a {@code persistence.xml} (BUG-20261223-01). The pool has one connection: each request that ends
 * gave it back.
 */
abstract class TransactionalObserversScenarios {

    private static final Pattern ALL_FROZEN = Pattern.compile("cdi extensions\\s+[1-9]\\d* extensions? frozen at build(?!,)");

    abstract String database();

    @Test
    @DisplayName("the application runs on the database of the class, its extensions frozen at build")
    void theDatabaseAndTheExtensions(VidocqApplication application) {
        assertEquals(database(), application.get("/api/orders/database").body());
        assertTrue(ALL_FROZEN.matcher(application.log()).find(), application::log);
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    @DisplayName("a commit is recorded after it, where the order is found, and what the observer wrote before it is kept")
    void aCommitIsRecorded(Store store, VidocqApplication application) {
        var id = "kept-" + store;

        var answer = application.post("/api/orders/" + store + "/" + id, "text/plain", "");

        assertEquals(200, answer.status(), () -> answer.body() + "\n" + application.log());
        assertEquals("before completion\ncommitted, order found", audit(application, id));
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    @DisplayName("a rollback is recorded in a transaction of its own, where the order is missing")
    void aRollbackIsRecorded(Store store, VidocqApplication application) {
        var id = "refused-" + store;

        var answer = application.post("/api/orders/" + store + "/" + id + "/refused", "text/plain", "");

        assertEquals(409, answer.status(), () -> answer.body() + "\n" + application.log());
        assertEquals("rolled back, order missing", audit(application, id));
    }

    private static String audit(VidocqApplication application, String id) {
        var audit = application.get("/api/orders/" + id + "/audit");
        assertEquals(200, audit.status(), () -> audit.body() + "\n" + application.log());
        return audit.body();
    }
}
