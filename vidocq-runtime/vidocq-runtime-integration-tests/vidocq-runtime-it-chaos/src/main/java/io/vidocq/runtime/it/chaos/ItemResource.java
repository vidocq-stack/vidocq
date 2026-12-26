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
package io.vidocq.runtime.it.chaos;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * {@code /api/items}: the requests of the chaos tests. The {@code held} ones stop at the {@link Gate} while they hold
 * a connection.
 */
@Path("/items")
@Produces(MediaType.TEXT_PLAIN)
public class ItemResource {

    @Inject
    Items items;

    @Inject
    DataSource dataSource;

    /** The note of an item, or {@code absent}: one borrow. */
    @GET
    @Path("/{name}")
    public String note(@PathParam("name") String name) {
        return items.findById(name).map(Item::getNote).orElse("absent");
    }

    /** Holds a connection of its own, out of any transaction, while it stands at the gate. */
    @GET
    @Path("/{name}/held")
    public String hold(@PathParam("name") String name) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            Gate.current().pass();
            try (ResultSet one = statement.executeQuery("SELECT 1")) {
                one.next();
                return name;
            }
        }
    }

    /** Writes an item in a transaction of its own. */
    @POST
    @Path("/{name}/{note}")
    @Transactional
    public String write(@PathParam("name") String name, @PathParam("note") String note) {
        items.save(new Item(name, note));
        return note;
    }

    /** Writes an item, then stands at the gate before the commit. */
    @POST
    @Path("/{name}/{note}/held")
    @Transactional
    public String writeAndHold(@PathParam("name") String name, @PathParam("note") String note) {
        items.save(new Item(name, note));
        Gate.current().pass();
        return note;
    }

    /** Writes an item, then fails: the transaction rolls back. */
    @POST
    @Path("/{name}/{note}/failing")
    @Transactional
    public String writeAndFail(@PathParam("name") String name, @PathParam("note") String note) {
        items.save(new Item(name, note));
        throw new IllegalStateException("This request fails after its write");
    }

    /** How many sessions of the database wait for a lock another one holds (H2). */
    @GET
    @Path("/sessions/blocked")
    public String blocked() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet count = statement.executeQuery(
                     "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL")) {
            count.next();
            return Integer.toString(count.getInt(1));
        }
    }
}
