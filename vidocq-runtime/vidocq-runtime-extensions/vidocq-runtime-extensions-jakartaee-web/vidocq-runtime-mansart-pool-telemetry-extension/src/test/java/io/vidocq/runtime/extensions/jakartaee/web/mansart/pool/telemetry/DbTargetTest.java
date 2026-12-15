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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.telemetry;

import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The database a span names, read from the JDBC URL as the OpenTelemetry semantic conventions spell it. */
class DbTargetTest {

    @Test
    void postgresqlGivesItsHostPortAndDatabase() {
        DbTarget target = DbTarget.of("jdbc:postgresql://db.example:5433/library?ssl=true");

        assertEquals("postgresql", target.system());
        assertEquals("library", target.namespace());
        assertEquals("db.example", target.host());
        assertEquals(5433, target.port());
    }

    @Test
    void anInMemoryH2DatabaseHasANameAndNoServer() {
        DbTarget target = DbTarget.of("jdbc:h2:mem:books;DB_CLOSE_DELAY=-1");

        assertEquals("h2", target.system());
        assertEquals("books", target.namespace());
        assertNull(target.host());
        assertEquals(-1, target.port());
    }

    @Test
    void systemsTakeTheirSemanticConventionNames() {
        assertEquals("microsoft.sql_server", DbTarget.of("jdbc:sqlserver://h:1433;databaseName=x").system());
        assertEquals("oracle.db", DbTarget.of("jdbc:oracle:thin:@//h:1521/svc").system());
        assertEquals("mariadb", DbTarget.of("jdbc:mariadb://h/x").system());
        assertEquals("other_sql", DbTarget.of(null).system());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', nullValues = "NONE", textBlock = """
            jdbc:postgresql://u:1234@h/db                          | h          | -1    | db
            jdbc:postgresql://u:1234@h:5432/db?ssl=true            | h          | 5432  | db
            jdbc:mysql://app:123456@h                              | h          | -1    | NONE
            jdbc:mysql://app:123456@h:3306,h2:3307/shop            | h          | 3306  | shop
            jdbc:postgresql://u:p@ss@h:5432/db                     | h          | 5432  | db
            jdbc:postgresql://u:4321@@h:5432/db                    | h          | 5432  | db
            jdbc:postgresql://@h:5432/db                           | h          | 5432  | db
            jdbc:postgresql://:9876@h:5432/db                      | h          | 5432  | db
            jdbc:postgresql://u:9876@[::1]:5432/db                 | ::1        | 5432  | db
            jdbc:postgresql://[::1]:5432/db                        | ::1        | 5432  | db
            jdbc:postgresql://[::1]/db                             | ::1        | -1    | db
            jdbc:postgresql://h/db                                 | h          | -1    | db
            jdbc:h2:tcp://h:9092/~/books;PASSWORD=1234             | h          | 9092  | books
            jdbc:oracle:thin:@//host:1521/svc                      | host       | 1521  | svc
            jdbc:oracle:thin:@host:1521:ORCL                       | host       | 1521  | ORCL
            jdbc:oracle:thin:scott/tiger@host:1521:ORCL            | host       | 1521  | ORCL
            jdbc:oracle:thin:scott/ti//ger@host                    | host       | -1    | NONE
            jdbc:oracle:thin:scott/4321@//host:1521/svc            | host       | 1521  | svc
            jdbc:oracle:thin:scott/"p@ss"@host:1521/svc            | host       | 1521  | svc
            jdbc:oracle:thin:@[::1]:1521/svc                       | ::1        | 1521  | svc
            jdbc:sqlserver://h:1433;user=a@b;password=5678         | h          | 1433  | NONE
            jdbc:derby://h:1527/books;user=a;password=5678         | h          | 1527  | books
            jdbc:sqlserver://h\\inst:1433;user=a@srv;password=p    | h          | 1433  | NONE
            jdbc:sqlserver://h:1433;databaseName=d;user=a@srv      | h          | 1433  | NONE
            jdbc:postgresql://h/db?user=a@b.example&ssl=true       | h          | -1    | db
            jdbc:postgresql://h/db?ssl=true& EMail =a@b.example    | h          | -1    | db
            jdbc:postgresql:///db                                  | NONE       | -1    | db
            jdbc:mariadb:sequential://h1,h2/db                     | h1         | -1    | db
            jdbc:db2://h:50000/db:user=a;password=b;               | h          | 50000 | db
            jdbc:oracle:thin:@tcps://h:2484/svc                    | h          | 2484  | svc
            jdbc:oracle:thin:@h:1521/svc?TNS_ADMIN=/w              | h          | 1521  | svc
            jdbc:oracle:thin:@[::1]x                               | ::1        | -1    | NONE
            """)
    void theServerIsReadAfterTheUserInfo(String url, String host, int port, String namespace) {
        DbTarget target = DbTarget.of(url);

        assertEquals(host, target.host());
        assertEquals(port, target.port());
        assertEquals(namespace, target.namespace());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "jdbc:postgresql://u:12;34@h:5432/db",
        "jdbc:postgresql://u:12/34@h:5432/db",
        "jdbc:postgresql://u:12?34@h:5432/db",
        "jdbc:postgresql://h:99999/db",
        "jdbc:postgresql://h:12345678901234567890/db",
        "jdbc:postgresql://h:/db",
        "jdbc:postgresql://[::1/db",
        "jdbc:postgresql://h%20x:5432/db",
        "jdbc:mysql://address=(host=h)(port=3306)/db",
        "jdbc:oracle:thin:scott/tiger",
        "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=h)(PORT=1521)))",
        "jdbc:oracle:thin:scott/1234@host:pwd:ORCL",
        "jdbc:oracle:thin:@//h:1521/svc?pw=a@b",
        "jdbc:oracle:thin:u/p@h:1521/svc?x=a@q:1",
        "jdbc:oracle:thin:u/p?q@h:1521/svc",
        "jdbc:oracle:thin:u/p;q@h:1521/svc",
        "jdbc:oracle:thin:@[::1:1521/svc",
        "jdbc:oracle:thin:@h::SID",
        "jdbc:oracle:th-in:@h:1521/svc",
        "jdbc:oracle:thin:@tc ps://h:1521/svc",
        "jdbc:postgresql://u:12;b=c@h/db",
        "jdbc:postgresql://u:12?b=c@h/db",
        "jdbc:postgresql://u:12/x?b=c@h/db",
        "jdbc:postgresql://u:12/x;b=c@h/db",
        "jdbc:postgresql://u;a=b:pw@h/db",
        "jdbc:postgresql://u?a=b:pw@h/db",
        "jdbc:postgresql://u:12;user=a@b;c@h/db",
        "jdbc:postgresql://h/db?password=p@ss",
        "jdbc:x:a b://u:12@h/db",
        "jdbc:postgresql://[]:5432/db",
        "jdbc:postgresql://[h]:5432/db",
        "jdbc:postgresql://[::1]x/db",
        "jdbc:postgresql://[::1]:/db",
        "jdbc:postgresql://[::1]:5432x/db",
    })
    void anUnreadableServerGivesNoAddressNorPort(String url) {
        DbTarget target = DbTarget.of(url);

        assertNull(target.host(), url);
        assertEquals(-1, target.port(), url);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "jdbc:postgresql://zed:4096@h:5432/db",
        "jdbc:postgresql://zed:40;96@h:5432/db",
        "jdbc:postgresql://zed:40/96@h:5432/db",
        "jdbc:postgresql://zed:40?96@h:5432/db",
        "jdbc:postgresql://zed:40@96@h:5432/db",
        "jdbc:postgresql://:4096@h:5432/db",
        "jdbc:mysql://zed:4096@h/db?password=4096",
        "jdbc:sqlserver://h;user=zed;password=4096",
        "jdbc:h2:tcp://h:9092/~/db;USER=zed;PASSWORD=4096",
        "jdbc:oracle:thin:zed/4096@h:1521:db",
        "jdbc:oracle:thin:zed/40@96@//h:1521/db",
        "jdbc:oracle:thin:zed/40//96@h",
        "jdbc:oracle:thin:@//h:1521/svc?zed=40@96",
        "jdbc:oracle:thin:zed/40@h:1521/svc?x=a@q:96",
        "jdbc:postgresql://zed:40?b=c@h/db",
        "jdbc:postgresql://zed:40/x;b=c@h/db",
        "jdbc:postgresql://zed;a=b:4096@h/db",
        "jdbc:db2://h:50000/db:user=zed;password=4096;",
        "jdbc:teradata://h/DATABASE=d,USER=zed,PASSWORD=4096",
    })
    void noPartOfTheCredentialsReachesTheTarget(String url) {
        DbTarget target = DbTarget.of(url);

        Arrays.stream(new String[] {target.system(), target.namespace(), target.host(),
                        String.valueOf(target.port())})
                .filter(Objects::nonNull)
                .forEach(value -> assertFalse(value.contains("zed") || value.contains("40")
                        || value.contains("96"), url + " -> " + target));
    }

    /** The control, bidirectional and line separator characters are built from their code points. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "jdbc:teradata://h/DATABASE=d,USER=a,PASSWORD=b",
        "jdbc:postgresql://h/db" + (char) 0x01 + "x",
        "jdbc:postgresql://h/d" + (char) 0x202e + "b",
        "jdbc:postgresql://h/d" + (char) 0x200e + "b",
        "jdbc:postgresql://h/d" + (char) 0x7f + "b",
        "jdbc:h2:mem:a=b",
        "jdbc:postgresql://h/d" + (char) 0x2028 + "b",
        "jdbc:postgresql://h/d" + (char) 0x2029 + "b",
        "jdbc:postgresql://h/d" + (char) 0x85 + "b",
    })
    void aNamespaceWithASettingOrAControlCharacterIsDropped(String url) {
        DbTarget target = DbTarget.of(url);

        assertNull(target.namespace(), url);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', nullValues = "NONE", textBlock = """
            jdbc:postgresql://h/                                   | h                | -1    | NONE
            jdbc:postgresql:db                                     | NONE             | -1    | NONE
            jdbc:postgresql://My-db_1.Example9:5432/db             | My-db_1.Example9 | 5432  | db
            jdbc:postgresql://[fe80::1%25eth0]/db                  | fe80::1%25eth0   | -1    | db
            jdbc:postgresql://[fe80::1,h]/db                       | NONE             | -1    | NONE
            jdbc:postgresql://[fe80::1/x]/db                       | NONE             | -1    | NONE
            jdbc:postgresql://h:-1/db                              | NONE             | -1    | NONE
            jdbc:postgresql://h:5x/db                              | NONE             | -1    | NONE
            jdbc:postgresql://h~/db                                | NONE             | -1    | NONE
            jdbc:postgresql://h{/db                                | NONE             | -1    | NONE
            jdbc:postgresql://h^/db                                | NONE             | -1    | NONE
            jdbc:postgresql://h[x/db                               | NONE             | -1    | NONE
            jdbc:postgresql://h@/db                                | NONE             | -1    | db
            jdbc:mysql:load-bal_ance://h/db                        | h                | -1    | db
            jdbc:x:a.b://h/db                                      | NONE             | -1    | NONE
            jdbc:x:a@b://h/db                                      | NONE             | -1    | NONE
            jdbc:x:a~b://h/db                                      | NONE             | -1    | NONE
            jdbc:oracle:thin:@                                     | NONE             | -1    | NONE
            jdbc:oracle:thin:@h:1521/                              | h                | 1521  | NONE
            jdbc:oracle:?x@h                                       | NONE             | -1    | NONE
            jdbc:oracle:Thin9:@H:1521:SID                          | H                | 1521  | SID
            jdbc:h2:ssl://h:9092/~/db                              | h                | 9092  | db
            jdbc:h2:mem:                                           | NONE             | -1    | NONE
            """)
    void theEdgesOfAUrlAreReadOrRefused(String url, String host, int port, String namespace) {
        DbTarget target = DbTarget.of(url);

        assertEquals(host, target.host(), url);
        assertEquals(port, target.port(), url);
        assertEquals(namespace, target.namespace(), url);
    }

    @Test
    void aUrlWithoutTheJdbcSchemeIsOtherSql() {
        DbTarget target = DbTarget.of("postgresql://zed:4096@h/db");

        assertEquals("other_sql", target.system());
        assertNull(target.host());
        assertNull(target.namespace());
    }

    @Test
    void aLongHostlessUrlIsReadInASinglePass() {
        String authority = "jdbc:postgresql://" + "a:".repeat(50_000) + "@".repeat(50_000) + "/" + "@".repeat(50_000);
        String settings = "jdbc:postgresql://h/db" + ";user=a@b".repeat(50_000);
        String oracle = "jdbc:oracle:thin:" + "u/".repeat(50_000) + "@".repeat(50_000) + "?x=a@".repeat(50_000);

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            DbTarget.of(authority);
            DbTarget.of(settings);
            DbTarget.of(oracle);
        });
    }
}
