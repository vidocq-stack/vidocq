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

import java.util.function.Consumer;

/**
 * HTTP router — maps path patterns to {@link Handler handlers}.
 * <p>
 * The router is itself a {@link Handler}: it can be used anywhere a handler
 * is expected (composition, nesting, wrapping by filters).
 *
 * <pre>{@code
 * var router = Router.builder()
 *     .get("/", _ -> Response.ok("Home"))
 *     .get("/users/{id}", req -> {
 *         var id = req.pathParams().get("id");
 *         return Response.ok("User " + id);
 *     })
 *     .group("/api", api -> api
 *         .filter(authFilter)
 *         .get("/health", _ -> Response.ok("UP"))
 *     )
 *     .build();
 * }</pre>
 *
 * <h2>Path patterns</h2>
 * <ul>
 *   <li>{@code /users} — literal</li>
 *   <li>{@code /users/{id}} — named parameter (captured in {@link Request#pathParams()})</li>
 *   <li>{@code /static/*} — wildcard (matches the rest of the path)</li>
 * </ul>
 */
public interface Router extends Handler {

    /** Creates a new router builder. */
    static Builder builder() {
        return new DefaultRouterBuilder();
    }

    /** Fluent builder for constructing a {@link Router}. */
    interface Builder {

        Builder get(String pattern, Handler handler);

        Builder head(String pattern, Handler handler);

        Builder post(String pattern, Handler handler);

        Builder put(String pattern, Handler handler);

        Builder delete(String pattern, Handler handler);

        Builder options(String pattern, Handler handler);

        Builder patch(String pattern, Handler handler);

        /** Registers a route for an arbitrary method. */
        Builder route(HttpMethod method, String pattern, Handler handler);

        /**
         * Route group with a common prefix.
         * Filters added within the group apply only to its routes and mounts, to all of them whatever the order of
         * the calls, inside the filters of this builder. Once this method has returned, the builder handed to
         * {@code routes} throws {@link IllegalStateException} on a new route, mount, filter or group.
         */
        Builder group(String prefix, Consumer<Builder> routes);

        /**
         * Adds a filter to all routes and mounts of this builder and of its groups, those registered before it as
         * well as after, until {@link #build()}: a router already built does not change. Filters run in the order
         * they were added, those of an enclosing builder first; a filter added more than once to a route's builders
         * runs once, at its outermost place.
         */
        Builder filter(Filter filter);

        /**
         * Mounts a sub-handler at the given path prefix (all methods, path stripping). A trailing slash changes
         * nothing: {@code /api/} is {@code /api}, and {@code /} is every path the routes do not match. The first
         * mount that matches answers, in registration order: mount {@code /} last.
         */
        Builder mount(String prefix, Handler handler);

        /**
         * Mounts a sub-handler at the given path prefix, controlling path stripping.
         * <p>
         * With {@code stripPrefix=true} (the behaviour of {@link #mount(String, Handler)}) the
         * prefix is removed before the handler runs: {@code Request.pathInfo()} is relative to the
         * mount (e.g. a {@code /api} mount sees {@code /rooms} for {@code /api/rooms}).
         * <p>
         * With {@code stripPrefix=false} the prefix is used for <em>routing only</em>: the handler
         * receives the <em>full</em> path ({@code pathInfo() == path()}). This suits handlers whose
         * resources carry absolute paths (e.g. a JAX-RS resource {@code @Path("/health")} mounted at
         * the {@code /health} prefix matches {@code GET /health}, {@code /health/live}, … without the
         * prefix doubling), while still leaving sibling prefixes (static {@code /}, {@code /api}) untouched.
         * <p>
         * The router chooses a mount on its routing key: the path with its dot and empty segments resolved, its path
         * parameters dropped and its escaped unreserved characters decoded. The filters of the mount, and a stripping
         * mount's handler, get that path; the handler of a mount that keeps its prefix gets the request its filters
         * pass on with the raw path, for a container that resolves the path under its own specification (a Servlet
         * {@code getRequestURI()} stays raw).
         */
        Builder mount(String prefix, Handler handler, boolean stripPrefix);

        /**
         * Adds the routes of a protocol module, or of any module that gives its routes as one unit: how a protocol
         * plugs into the router. The routes are added to a group of this builder with no prefix of its own
         * ({@link Routes#addTo}): they are routed as the routes registered directly, get the filters of this builder
         * (those added before this call and after it), and a filter they add applies to them only. A route that
         * hands the exchange over to its protocol answers a {@link Takeover}.
         * <pre>{@code
         * Router.builder()
         *     .get("/", _ -> Response.ok("Home"))
         *     .add(WebSocketRoutes.webSocket("/chat/{room}", chat))     // chappe-websocket
         *     .add(GrpcRoutes.grpc("/echo.EchoService/Echo", echo))     // chappe-grpc
         *     .build();
         * }</pre>
         *
         * @param routes the routes to add
         * @return this builder
         * @throws IllegalStateException if {@code routes} calls {@link #notFound(Handler)}, which a group refuses
         */
        Builder add(Routes routes);

        /**
         * Handler for unmatched routes (404 by default). Set on the root builder only: the builder of a group throws
         * {@link IllegalStateException}, as the router has one fallback.
         */
        Builder notFound(Handler handler);

        /**
         * Builds the immutable router.
         * <p>
         * Two routes of the same method and pattern are refused: the second one could never answer. They are the
         * same when their patterns, with the prefix of the groups applied, match exactly the same paths: the same text,
         * a trailing slash apart, or the same text with a {@code {param}} named otherwise ({@code /users/{id}} and
         * {@code /users/{userId}}). A route of another method, a {@code HEAD} route next to a {@code GET} one, routes
         * that only overlap ({@code /users/me} and {@code /users/{id}}, a wildcard and a literal) and mounts are not
         * duplicates.
         *
         * @return the router
         * @throws IllegalStateException if two routes have the same method and pattern; the message names every
         *     duplicate, with its method, its pattern and where it was registered
         */
        Router build();
    }
}
