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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Creates the tables when the container has started: the test needs no migration tool. */
@ApplicationScoped
public class Schema {

    @Inject
    DataSource pool;

    void create(@Observes @Initialized(ApplicationScoped.class) Object started) {
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS placed_order (id VARCHAR(64) PRIMARY KEY,"
                    + " label VARCHAR(64) NOT NULL)");
            statement.execute("CREATE TABLE IF NOT EXISTS audit_entry (id VARCHAR(128) PRIMARY KEY,"
                    + " order_id VARCHAR(64) NOT NULL, outcome VARCHAR(64) NOT NULL)");
        } catch (SQLException e) {
            throw new IllegalStateException("The tables of the test could not be created", e);
        }
    }
}
