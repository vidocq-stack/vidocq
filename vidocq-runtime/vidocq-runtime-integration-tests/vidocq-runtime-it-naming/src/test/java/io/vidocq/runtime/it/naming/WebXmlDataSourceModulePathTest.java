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
package io.vidocq.runtime.it.naming;

import io.vidocq.runtime.core.VidocqBootstrap;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.InitialContext;
import javax.sql.DataSource;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The pools of the {@code <data-source>}s of web.xml and of a web fragment, in the assembled runtime. */
@SuppressWarnings("BanJNDI") // the JNDI lookups are what this test checks, against Vidocq's own naming
class WebXmlDataSourceModulePathTest {

    private static final String URL = "jdbc:h2:mem:vidocq-it-naming-warehouse";
    private static VidocqBootstrap bootstrap;

    @BeforeAll
    static void boot() throws SQLException {
        bootstrap = VidocqBootstrap.create().configure().start();
        try (var connection = desk().injected().getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS shelves (id BIGINT PRIMARY KEY)");
        }
    }

    @AfterAll
    static void shutdown() {
        if (bootstrap != null) {
            bootstrap.shutdown();
        }
    }

    private static WarehouseDesk desk() {
        return CDI.current().select(WarehouseDesk.class).get();
    }

    private static DataSource lookup(String name) throws Exception {
        return (DataSource) new InitialContext().lookup(name);
    }

    private static String url(DataSource source) throws SQLException {
        try (var connection = source.getConnection()) {
            return connection.getMetaData().getURL();
        }
    }

    /** And not the database of the {@code @DataSourceDefinition}, which the descriptor replaces. */
    @Test
    void theNameTheResourceAndTheInjectionReachTheDatabaseOfWebXml() throws Exception {
        for (DataSource source : List.of(lookup("java:app/jdbc/warehouse"), lookup("java:comp/env/jdbc/warehouse"),
                desk().looked(), desk().injected())) {
            assertEquals(URL, url(source));
        }
    }

    @Test
    void theDataSourceOfAFragmentIsAPoolToo() throws Exception {
        assertEquals("jdbc:h2:mem:vidocq-it-naming-returns", url(desk().returns()));
        assertEquals("jdbc:h2:mem:vidocq-it-naming-returns", url(lookup("java:comp/env/jdbc/returns")));
    }

    @Test
    void theNameTakesPartInTheTransaction() throws Exception {
        var transaction = CDI.current().select(UserTransaction.class).get();

        transaction.begin();
        try {
            insert(lookup("java:app/jdbc/warehouse"), 1);
        } finally {
            transaction.rollback();
        }
        assertEquals(0, shelves(), "the rolled back row is not there");

        transaction.begin();
        insert(desk().looked(), 2);
        transaction.commit();
        assertEquals(1, shelves(), "the committed row is there");
    }

    /** {@code VIDOCQ_POOL_JDBC_WAREHOUSE_PASSWORD} of the pom: the first connection gives the H2 user its password. */
    @Test
    void thePasswordComesFromTheEnvironment() {
        String password = System.getenv("VIDOCQ_POOL_JDBC_WAREHOUSE_PASSWORD");

        assertDoesNotThrow(() -> DriverManager.getConnection(URL, "sa", password).close());
        assertThrows(SQLException.class, () -> DriverManager.getConnection(URL, "sa", ""));
    }

    private static void insert(DataSource source, long id) throws SQLException {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("INSERT INTO shelves (id) VALUES (?)")) {
            statement.setLong(1, id);
            statement.executeUpdate();
        }
    }

    private static long shelves() throws SQLException {
        try (var connection = desk().injected().getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM shelves")) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
