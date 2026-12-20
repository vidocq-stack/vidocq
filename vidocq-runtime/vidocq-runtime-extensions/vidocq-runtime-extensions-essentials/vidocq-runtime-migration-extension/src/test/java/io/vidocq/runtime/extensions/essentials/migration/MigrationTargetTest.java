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
package io.vidocq.runtime.extensions.essentials.migration;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The text of a target never carries the credentials its JDBC URL may hold. */
class MigrationTargetTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            jdbc:postgresql://zed:4096@h:5432/db              | jdbc:postgresql:…
            jdbc:mysql://h/db?user=zed&password=4096          | jdbc:mysql:…
            jdbc:sqlserver://h:1433;user=zed;password=4096    | jdbc:sqlserver:…
            jdbc:oracle:thin:zed/4096@host:1521:ORCL          | jdbc:oracle:…
            jdbc:h2:mem:db;USER=zed;PASSWORD=4096             | jdbc:h2:…
            JDBC:PostgreSQL://zed:4096@h/db                   | jdbc:PostgreSQL:…
            jdbc:informix-sqli://h:1533/db:user=zed           | jdbc:informix-sqli:…
            jdbc:a.b_c://zed:4096@h                           | jdbc:a.b_c:…
            jdbc:A9z:zed                                      | jdbc:A9z:…
            jdbc:a~zed:4096                                   | jdbc:…
            jdbc:a@zed:4096                                   | jdbc:…
            jdbc:a[zed:4096                                   | jdbc:…
            not-a-jdbc-url-zed-4096                           | jdbc:…
            jdbc:zed4096                                      | jdbc:…
            jdbc::zed4096                                     | jdbc:…
            jdbc:zed 4096:x                                   | jdbc:…
            jdbc:                                             | jdbc:…
            """)
    void theUrlShowsItsSubProtocolOnly(String url, String shown) {
        String text = new MigrationTarget("default", url, "sa", "pw", List.of()).toString();

        assertTrue(text.contains("jdbcUrl=" + shown + ","), text);
        assertFalse(text.contains("zed") || text.contains("4096"), text);
    }

    @Test
    void aSubProtocolOfMoreThan32CharactersIsNotShown() {
        String name = "a".repeat(32);

        assertEquals("jdbc:" + name + ":…", MigrationTarget.shownJdbcUrl("jdbc:" + name + "://zed@h"));
        assertEquals("jdbc:…", MigrationTarget.shownJdbcUrl("jdbc:" + name + "b://zed@h"));
        assertEquals("jdbc:…", MigrationTarget.shownJdbcUrl("jdbc:" + name + "b"));
    }

    @Test
    void aMissingUrlShowsAsNoSubProtocol() {
        String text = new MigrationTarget("default", null, "sa", null, List.of()).toString();

        assertTrue(text.contains("jdbcUrl=jdbc:…,"), text);
        assertTrue(text.contains("password=null,"), text);
    }

    @Test
    void theAccessorStillGivesTheWholeUrl() {
        String url = "jdbc:postgresql://zed:4096@h:5432/db";

        assertEquals(url, new MigrationTarget("default", url, "sa", "pw", List.of()).jdbcUrl());
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"history", "_h1", "app.history", "A_b.C_d"})
    void aTableNameIsAnIdentifierOptionallyPrefixedByASchema(String name) {
        assertTrue(MigrationTarget.isHistoryTableName(name), name);
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"1history", "a-b", "a b", ".h", "a.", "a.b.c", "a;b",
            "a\"b", "drop table x;--", ""})
    void anythingElseIsNotATableName(String name) {
        assertFalse(MigrationTarget.isHistoryTableName(name), name);
    }
}
