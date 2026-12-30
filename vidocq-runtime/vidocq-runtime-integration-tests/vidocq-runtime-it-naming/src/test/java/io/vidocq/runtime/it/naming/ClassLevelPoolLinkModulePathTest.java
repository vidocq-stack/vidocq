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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A class-level {@code @Resource} may link to a name the pools answer, as a {@code vidocq.naming.*} link may
 * (Vauban BUG-20261230-75): the pool of that name, the default pool, the pool of a {@code @DataSourceDefinition}.
 * The application starts, and each link and the field that names one reach their database.
 */
@SuppressWarnings("BanJNDI") // the JNDI lookups are what this test checks, against Vidocq's own naming
class ClassLevelPoolLinkModulePathTest {

    private static final String AUDIT_URL = "jdbc:h2:mem:vidocq-it-naming-audit";
    private static final String DEFAULT_URL = "jdbc:h2:mem:vidocq-it-naming-default";

    private static VidocqBootstrap bootstrap;

    @BeforeAll
    static void boot() {
        bootstrap = VidocqBootstrap.create().configure().start();
    }

    @AfterAll
    static void shutdown() {
        if (bootstrap != null) {
            bootstrap.shutdown();
        }
    }

    @Test
    void a_class_level_link_to_a_pool_name_reaches_that_pool() throws Exception {
        assertEquals(AUDIT_URL, urlOf(looked("java:comp/env/jdbc/linked-audit")));
    }

    @Test
    void a_class_level_link_to_the_default_data_source_reaches_the_default_pool() throws Exception {
        assertEquals(DEFAULT_URL, urlOf(looked("java:comp/env/jdbc/linked-default")));
    }

    @Test
    void a_class_level_link_to_a_data_source_definition_reaches_its_pool() throws Exception {
        assertEquals(ShippingDesk.URL, urlOf(looked("java:comp/env/jdbc/linked-shipping")));
    }

    @Test
    void a_field_that_names_the_link_is_injected_with_the_pool() throws Exception {
        assertEquals(AUDIT_URL, urlOf(CDI.current().select(PoolLinkDesk.class).get().audit()));
    }

    private static DataSource looked(String name) throws NamingException {
        return (DataSource) new InitialContext().lookup(name);
    }

    private static String urlOf(DataSource source) throws SQLException {
        try (var connection = source.getConnection()) {
            return connection.getMetaData().getURL();
        }
    }
}
