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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The name of the history table is written into SQL unquoted: the constructor is the one entry point, and it
 * refuses anything but a plain identifier, optionally prefixed by a schema, before any statement runs.
 */
class HistoryTableTest {

    @ParameterizedTest
    @ValueSource(strings = {"history; DROP TABLE users", "history--", "a b", "a.b.c", "a..b", ".a", "a.", "1abc",
            "\"history\"", "history'", "a.b;", "", " ", "hist\nory", "his\u00e9tory", "a/*x*/", "a.1b"})
    void aNameThatIsNoPlainIdentifierIsRefusedNamingIt(String name) {
        var e = assertThrows(IllegalArgumentException.class, () -> new HistoryTable(name));

        assertTrue(e.getMessage().contains("is not a table name"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "_history", "app.schema_history", "A1.b2", "vdsmlt_schema_history"})
    void aPlainIdentifierIsAccepted(String name) {
        assertEquals(name, new HistoryTable(name).name());
    }

    @Test
    void noNameMeansTheDefaultTable() {
        assertEquals(HistoryTable.DEFAULT_NAME, new HistoryTable(null).name());
    }
}
