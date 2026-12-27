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

import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** {@code /api/orders}: places an order in a transaction, or refuses it once it is written; reads its audit. */
@Path("/orders")
@Produces(MediaType.TEXT_PLAIN)
public class OrderResource {

    @PersistenceContext
    EntityManager unit;

    @Inject
    Orders orders;

    @Inject
    Event<OrderPlaced> events;

    @Inject
    DataSource pool;

    @POST
    @Path("/{store}/{id}")
    @Transactional
    public String place(@PathParam("store") String store, @PathParam("id") String id) {
        write(Store.valueOf(store), id);
        return "placed";
    }

    @POST
    @Path("/{store}/{id}/refused")
    @Transactional
    public String placeThenRefuse(@PathParam("store") String store, @PathParam("id") String id) {
        write(Store.valueOf(store), id);
        throw new ClientErrorException("refused once written", Response.Status.CONFLICT);
    }

    private void write(Store store, String id) {
        var order = new PlacedOrder(id, "placed through the " + store);
        switch (store) {
            case UNIT -> unit.persist(order);
            case REPOSITORY -> orders.save(order);
        }
        events.fire(new OrderPlaced(id, store));
    }

    /** What the observers recorded of the order, one line each. */
    @GET
    @Path("/{id}/audit")
    public String audit(@PathParam("id") String id) {
        return String.join("\n", unit.createQuery(
                "SELECT e.outcome FROM AuditEntry e WHERE e.orderId = :id ORDER BY e.outcome", String.class)
                .setParameter("id", id).getResultList());
    }

    @GET
    @Path("/database")
    public String database() throws SQLException {
        try (Connection connection = pool.getConnection()) {
            return connection.getMetaData().getDatabaseProductName();
        }
    }
}
