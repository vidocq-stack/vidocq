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
package io.vidocq.transport.chappe.api;

/**
 * Routes added to a {@link Router} as one unit, through {@link Router.Builder#add(Routes)}: the way a protocol plugs
 * into a router (the {@code WebSocketRoutes} of chappe-websocket, the {@code GrpcRoutes} of chappe-grpc), and so may
 * any other module that registers several routes, a mount or a filter together:
 * <pre>{@code
 * Routes health = router -> router.get("/live", _ -> Response.ok("UP")).get("/ready", _ -> Response.ok("UP"));
 *
 * Router.builder()
 *     .get("/", _ -> Response.ok("Home"))
 *     .add(health)
 *     .build();
 * }</pre>
 * The routes are plain routes and mounts of the builder they are added to: the same matching, the same order (the
 * first route that matches answers), the same filters, and the same check: {@link Router.Builder#build()} refuses a
 * method and a pattern registered twice, a route of these routes and a route of the builder included. A route that
 * hands the exchange over to its protocol answers a {@link Takeover}.
 */
@FunctionalInterface
public interface Routes {

    /**
     * Registers these routes on {@code router}. It is the builder of a group without a prefix of its own: the prefix
     * and the filters of the builder {@link Router.Builder#add(Routes)} was called on apply, a filter added here
     * applies to these routes only, and {@link Router.Builder#notFound(Handler)} throws.
     *
     * @param router where the routes go
     */
    void addTo(Router.Builder router);
}
