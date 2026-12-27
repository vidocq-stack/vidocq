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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.runtime.core.VidocqBootstrap;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * vidocq#297: in the assembled runtime, a {@code @Resource} site of a bean is injected with what its
 * {@code java:} name answers — the pool, through the naming extension and vauban-resources — and a class-level
 * reference is bound as a link of the component environment.
 */
@SuppressWarnings("BanJNDI") // the JNDI lookups are what this test checks, against Vidocq's own naming
class ResourceInjectionModulePathTest {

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

    private static DataSource auditBean() {
        return CDI.current().select(DataSource.class, NamedLiteral.of("audit")).get();
    }

    @Test
    void a_resource_field_with_lookup_is_injected_with_the_pool() {
        assertSame(auditBean(), CDI.current().select(ResourceLedger.class).get().audit());
    }

    @Test
    void a_resource_field_with_a_name_is_injected_with_the_same_pool() {
        assertSame(auditBean(), CDI.current().select(ResourceLedger.class).get().auditByName());
    }

    @Test
    void the_injected_pool_reaches_the_database() throws Exception {
        try (var connection = CDI.current().select(ResourceLedger.class).get().audit().getConnection()) {
            assertTrue(connection.isValid(1));
        }
    }

    @Test
    void a_class_level_resource_is_bound_as_a_link_of_the_environment() throws Exception {
        assertSame(auditBean(), new InitialContext().lookup("java:comp/env/jdbc/ledger"));
    }

    @Test
    void a_resource_field_is_injected_with_an_env_entry_of_the_web_descriptor() {
        assertEquals(42, CDI.current().select(ResourceLedger.class).get().limit());
    }
}
