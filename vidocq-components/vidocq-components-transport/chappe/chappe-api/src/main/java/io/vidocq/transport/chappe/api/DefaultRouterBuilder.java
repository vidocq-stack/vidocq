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

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import io.vidocq.transport.chappe.api.internal.PathNormalization;

/**
 * Default implementation of {@link Router.Builder}.
 */
final class DefaultRouterBuilder implements Router.Builder {

    /**
     * A route as registered: {@code pattern} is the whole pattern, the prefix of the groups included; {@code prefix}
     * is that group prefix alone, kept to say where a refused duplicate was registered.
     */
    private record Route(HttpMethod method, String pattern, String prefix, Handler handler, Scope scope) {

        /** What an error message says of this registration: its method, its whole pattern and where it was added. */
        String describe() {
            String where = prefix.isEmpty()
                    ? "at the root"
                    : "in group \"" + prefix + "\" as " + pattern.substring(prefix.length());
            return method + " " + pattern + " (registered " + where + ")";
        }
    }

    private record Mount(String prefix, Handler handler, Scope scope, boolean stripPrefix) {}

    /**
     * What {@link CompiledRouter#matchPath} returns when the path does not match. A match without capture
     * returns an ordinary empty map, so "no match" needs a value of its own: this map is empty
     * too, but its type tells it apart without an allocation per lookup.
     */
    private static final class NoMatch extends AbstractMap<String, String> {
        @Override
        public Set<Map.Entry<String, String>> entrySet() {
            return Set.of();
        }
    }

    private static final Map<String, String> NO_MATCH = new NoMatch();

    private final List<Route> routes = new ArrayList<>();
    private final List<Mount> mounts = new ArrayList<>();
    private final List<Filter> filters = new ArrayList<>();
    /**
     * The filters of this builder's scope: those of the enclosing builders, then this one's. A route or mount keeps
     * the scope, and {@link #build()} reads it, so a filter added after the routes of its scope guards them too
     * (BUG-20261219-44).
     */
    private final Scope scope;

    private final String prefix;
    /** {@code false} for the builder a {@link #group} hands out, whose routes the parent builds. */
    private final boolean root;
    /** Set on the builder of a group once {@link #group} has returned: a later call would be lost. */
    private volatile boolean closed;

    private Handler notFoundHandler = _ -> Response.of(StatusCode.NOT_FOUND);

    DefaultRouterBuilder() {
        this.prefix = "";
        this.root = true;
        this.scope = new Scope(List.of(filters));
    }

    private DefaultRouterBuilder(String prefix, Scope enclosing) {
        this.prefix = prefix;
        this.root = false;
        this.scope = enclosing.within(filters);
    }

    /**
     * The filters of a scope: the lists of the builders it sits in, outer builder first, each in the order its
     * filters were added. Until {@link #build()} they are the builders' own lists, still growing.
     */
    private record Scope(List<List<Filter>> levels) {

        /** The scope of a group of this scope whose own filters are {@code filters}. */
        Scope within(List<Filter> filters) {
            var nested = new ArrayList<>(levels);
            nested.add(filters);
            return new Scope(List.copyOf(nested));
        }

        /**
         * This scope with its filters as they stand now, in one list that no longer changes. A filter added more than
         * once in the scope, in a group and at the root for instance, runs once, at its outermost place.
         */
        Scope frozen() {
            var all = new ArrayList<Filter>();
            for (var level : levels) {
                for (var filter : level) {
                    if (!all.contains(filter)) {
                        all.add(filter);
                    }
                }
            }
            return new Scope(List.of(List.copyOf(all)));
        }

        /** {@code handler} behind the filters of this scope, the first one outermost. */
        Handler wrap(Handler handler) {
            Handler h = handler;
            for (int l = levels.size() - 1; l >= 0; l--) {
                var level = levels.get(l);
                for (int i = level.size() - 1; i >= 0; i--) {
                    h = level.get(i).apply(h);
                }
            }
            return h;
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("This builder belongs to a group whose configurator has returned:"
                    + " a route, mount or filter added now would never be routed; add it inside the configurator");
        }
    }

    @Override
    public Router.Builder get(String pattern, Handler handler) {
        return route(HttpMethod.GET, pattern, handler);
    }

    @Override
    public Router.Builder head(String pattern, Handler handler) {
        return route(HttpMethod.HEAD, pattern, handler);
    }

    @Override
    public Router.Builder post(String pattern, Handler handler) {
        return route(HttpMethod.POST, pattern, handler);
    }

    @Override
    public Router.Builder put(String pattern, Handler handler) {
        return route(HttpMethod.PUT, pattern, handler);
    }

    @Override
    public Router.Builder delete(String pattern, Handler handler) {
        return route(HttpMethod.DELETE, pattern, handler);
    }

    @Override
    public Router.Builder options(String pattern, Handler handler) {
        return route(HttpMethod.OPTIONS, pattern, handler);
    }

    @Override
    public Router.Builder patch(String pattern, Handler handler) {
        return route(HttpMethod.PATCH, pattern, handler);
    }

    @Override
    public Router.Builder route(HttpMethod method, String pattern, Handler handler) {
        checkOpen();
        routes.add(new Route(method, prefix + pattern, prefix, handler, scope));
        return this;
    }

    @Override
    public Router.Builder group(String groupPrefix, Consumer<Router.Builder> configurator) {
        checkOpen();
        var child = new DefaultRouterBuilder(prefix + groupPrefix, scope);
        try {
            configurator.accept(child);
        } finally {
            child.closed = true;
        }
        // The child's routes and mounts keep its scope: this builder's filters and the group's, read at build().
        routes.addAll(child.routes);
        mounts.addAll(child.mounts);
        return this;
    }

    @Override
    public Router.Builder add(Routes contributed) {
        Objects.requireNonNull(contributed, "routes");
        // A group without a prefix: the routes get this builder's filters, and the filters they add are theirs alone.
        return group("", contributed::addTo);
    }

    @Override
    public Router.Builder mount(String mountPrefix, Handler handler) {
        return mount(mountPrefix, handler, true);
    }

    @Override
    public Router.Builder mount(String mountPrefix, Handler handler, boolean stripPrefix) {
        checkOpen();
        mounts.add(new Mount(routedPrefix(prefix + mountPrefix), handler, scope, stripPrefix));
        return this;
    }

    /** The prefix the paths are compared with: none for the root, {@code /api} for {@code /api/} (BUG-20261205-15). */
    private static String routedPrefix(String mountPrefix) {
        return mountPrefix.endsWith("/") ? mountPrefix.substring(0, mountPrefix.length() - 1) : mountPrefix;
    }

    @Override
    public Router.Builder filter(Filter filter) {
        checkOpen();
        filters.add(Objects.requireNonNull(filter, "filter"));
        return this;
    }

    @Override
    public Router.Builder notFound(Handler handler) {
        checkOpen();
        if (!root) {
            throw new IllegalStateException("The notFound handler is set on the root Router.Builder, the one whose"
                    + " build() runs, not on the builder of a group");
        }
        this.notFoundHandler = handler;
        return this;
    }

    @Override
    public Router build() {
        // Each route and mount gets the filters of its scope as they stand now, whatever the order of the calls.
        var snapshot = routes.stream()
                .map(r -> new Route(
                        r.method(),
                        r.pattern(),
                        r.prefix(),
                        r.handler(),
                        r.scope().frozen()))
                .toList();
        refuseDuplicates(snapshot);
        var mountSnapshot = mounts.stream()
                .map(m -> new Mount(m.prefix(), m.handler(), m.scope().frozen(), m.stripPrefix()))
                .toList();
        var fallback = notFoundHandler;

        // Fast path: static routes (without {param} or /*) indexed by (path -> method -> route).
        // O(1) for common case. Parameterized patterns go into dynamicRoutes.
        var staticByPath = new HashMap<String, EnumMap<HttpMethod, Route>>();
        var dynamicRoutes = new ArrayList<Route>();
        for (var r : snapshot) {
            String normPattern = normalize(r.pattern());
            if (isStaticPattern(normPattern)) {
                staticByPath
                        .computeIfAbsent(normPattern, _ -> new EnumMap<>(HttpMethod.class))
                        .put(r.method(), r); // no duplicate: refuseDuplicates ran above
            } else {
                dynamicRoutes.add(r);
            }
        }
        return new CompiledRouter(
                Map.copyOf(staticByPath), List.copyOf(dynamicRoutes), mountSnapshot, fallback, scope.frozen());
    }

    /**
     * Refuses two routes of the same method and pattern: the second one would never answer. They are the same when
     * their {@linkplain #duplicateKey patterns} match exactly the same paths, so {@code /users/{id}} and
     * {@code /users/{userId}} are one route, and {@code /users} and {@code /users/} too. Every duplicate is reported
     * in one message, so that a configuration with several mistakes shows them all. Routes that merely overlap
     * ({@code /users/me} and {@code /users/{id}}, a wildcard and a literal) are not duplicates, and neither are mounts.
     */
    private static void refuseDuplicates(List<Route> routes) {
        var first = new HashMap<String, Route>();
        var refusals = new ArrayList<String>();
        for (var route : routes) {
            var earlier = first.putIfAbsent(route.method() + " " + duplicateKey(route.pattern()), route);
            if (earlier != null) {
                refusals.add("  " + route.describe() + " repeats " + earlier.describe());
            }
        }
        if (!refusals.isEmpty()) {
            throw new IllegalStateException("Two routes of the same method and pattern: the second one would never be"
                    + " reached. Remove it, give it another pattern or method, or serve both from one route:\n"
                    + String.join("\n", refusals));
        }
    }

    /**
     * The pattern as the router matches it: the trailing slash dropped, and every {@code {name}} segment standing for
     * any one segment whatever its name. A pattern ending in {@code /*} is compared as written, as the matching does
     * not read the segments of a wildcard pattern.
     */
    private static String duplicateKey(String pattern) {
        String normalized = normalize(pattern);
        if (normalized.endsWith("/*") || normalized.indexOf('{') < 0) {
            return normalized;
        }
        var segments = normalized.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].startsWith("{") && segments[i].endsWith("}")) {
                segments[i] = "{}";
            }
        }
        return String.join("/", segments);
    }

    /**
     * The router {@link #build()} returns: an immutable snapshot of the routes, mounts and filters.
     * A class rather than a record, so that a router keeps the identity equality it always had.
     */
    private static final class CompiledRouter implements Router {

        /** Routes without a capture or a trailing wildcard, by path then method. */
        private final Map<String, EnumMap<HttpMethod, Route>> staticIndex;
        /** The parameterized routes, scanned in registration order. */
        private final List<Route> dynamicRoutes;

        private final List<Mount> mounts;
        /** The handler answering when nothing matches, behind the filters of the root builder. */
        private final Handler fallback;
        /** The filters of the root builder, which the answers of the router itself (404, 405) also pass through. */
        private final Scope root;

        CompiledRouter(
                Map<String, EnumMap<HttpMethod, Route>> staticIndex,
                List<Route> dynamicRoutes,
                List<Mount> mounts,
                Handler notFound,
                Scope root) {
            this.staticIndex = staticIndex;
            this.dynamicRoutes = dynamicRoutes;
            this.mounts = mounts;
            this.root = root;
            this.fallback = root.wrap(notFound);
        }

        /**
         * Routes {@code raw} on its path normalized once ({@link PathNormalization#normalize}) and read as a Servlet
         * container reads it ({@link PathNormalization#routingKey}): every route, mount and filter chain sees that
         * path, in {@code path()}, {@code pathInfo()} and {@code uri()}; only the handler of a mount that keeps its
         * prefix gets the path as it came, for a container that resolves it the way its own specification says. A
         * path that does not resolve within the root, or spells a dot segment another way, is refused with 400 before
         * any filter runs (BUG-20261219-43), and so is a path whose routing key would hold an escape the path did not
         * (BUG-20270101-62).
         */
        @Override
        public Response handle(Request raw) throws Exception {
            String normalized = PathNormalization.normalize(raw.path());
            if (normalized == null) {
                return Response.builder()
                        .status(StatusCode.BAD_REQUEST)
                        .body("The request path does not resolve within the root")
                        .build();
            }
            String key = PathNormalization.routingKey(normalized);
            if (key == null) {
                return Response.builder()
                        .status(StatusCode.BAD_REQUEST)
                        .body("The request path holds an ambiguous percent sign")
                        .build();
            }
            Request request = key.equals(raw.path()) ? raw : withNormalizedPath(raw, key);
            String path = withoutTrailingSlash(key);
            HttpMethod method = request.method();
            // Auto HEAD for GET routes (RFC 9110 §9.3.2)
            boolean tryHeadAsGet = method == HttpMethod.HEAD;

            // Fast path: static routes, O(1) for the common case.
            var methodsForPath = staticIndex.get(path);
            if (methodsForPath != null) {
                Route route = staticRoute(methodsForPath, method, tryHeadAsGet);
                if (route != null) {
                    return invoke(route, request, Collections.emptyMap());
                }
                // Path matched but method did not: 405, aggregated with the dynamic routes below.
            }

            // Dynamic scan: parameterized patterns. A non-null set means the path matched.
            Set<HttpMethod> allowedMethods = methodsForPath != null ? EnumSet.copyOf(methodsForPath.keySet()) : null;
            for (var route : dynamicRoutes) {
                // Matched on the routing key, the captures still undecoded: a malformed escape in a capture no longer
                // stops the route loop before the later literal segments are compared (BUG-20261216-13).
                Map<String, String> params = matchPath(route.pattern(), path);
                if (isMatch(params)) {
                    allowedMethods = withAllowed(allowedMethods, route.method());
                    if (methodMatches(route, method, tryHeadAsGet)) {
                        return invokeDecoded(route, request, params);
                    }
                }
            }

            // 405 Method Not Allowed if path matches but method does not (RFC 9110 §15.5.6)
            if (allowedMethods != null) {
                Set<HttpMethod> allowed = allowedMethods;
                return root.wrap(_ -> methodNotAllowed(allowed, tryHeadAsGet)).handle(request);
            }
            return dispatchToMount(raw, request, path);
        }

        /**
         * Checks the mounts (after the routes, before notFound), on the normalized {@code path}: {@code request} has
         * it, {@code raw} is the request as it came.
         */
        private Response dispatchToMount(Request raw, Request request, String path) throws Exception {
            for (var mount : mounts) {
                if (path.equals(mount.prefix()) || path.startsWith(mount.prefix() + "/")) {
                    // stripPrefix=false: routing-only, the handler sees the full path (pathInfo == path), so
                    // resources with absolute @Path match without the prefix doubling. Its filters see the path the
                    // mount was chosen on; the handler alone gets it as it came: a Servlet or REST container
                    // resolves it itself (getRequestURI stays raw).
                    Handler h = mount.scope()
                            .wrap(mount.stripPrefix() ? mount.handler() : withRawPathOf(raw, mount.handler()));
                    // stripPrefix=true: handler sees the path relative to the mount (context stripping).
                    return h.handle(mount.stripPrefix() ? withMount(request, mount.prefix(), path) : request);
                }
            }
            return fallback.handle(request);
        }

        /** Trailing-slash normalization of a request path: /users/ becomes /users (except /). */
        private static String withoutTrailingSlash(String path) {
            return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        }

        private static Route staticRoute(
                EnumMap<HttpMethod, Route> methodsForPath, HttpMethod method, boolean tryHeadAsGet) {
            Route route = methodsForPath.get(method);
            if (route == null && tryHeadAsGet) {
                route = methodsForPath.get(HttpMethod.GET);
            }
            return route;
        }

        private static Set<HttpMethod> withAllowed(Set<HttpMethod> allowedMethods, HttpMethod method) {
            Set<HttpMethod> allowed = allowedMethods != null ? allowedMethods : EnumSet.noneOf(HttpMethod.class);
            allowed.add(method);
            return allowed;
        }

        private static boolean methodMatches(Route route, HttpMethod method, boolean tryHeadAsGet) {
            return route.method() == method || (tryHeadAsGet && route.method() == HttpMethod.GET);
        }

        private static Response methodNotAllowed(Set<HttpMethod> allowedMethods, boolean tryHeadAsGet) {
            if (tryHeadAsGet) allowedMethods.add(HttpMethod.HEAD);
            var allow =
                    String.join(", ", allowedMethods.stream().map(Enum::name).toList());
            return Response.builder()
                    .status(StatusCode.METHOD_NOT_ALLOWED)
                    .header("Allow", allow)
                    .build();
        }

        private static boolean isMatch(Map<String, String> params) {
            return !(params instanceof NoMatch);
        }

        private static Response invoke(Route route, Request request, Map<String, String> params) throws Exception {
            var routedRequest = params.isEmpty() ? request : withPathParams(request, params);
            return route.scope().wrap(route.handler()).handle(routedRequest);
        }

        /**
         * Matches a pattern against a path. Returns the captured params (empty when the pattern has
         * none), or {@code NO_MATCH} if the path does not match: test the result with {@link #isMatch}.
         */
        private static Map<String, String> matchPath(String pattern, String path) {
            // Also normalize trailing slash on pattern
            String normPattern = normalize(pattern);
            if (normPattern.equals(path)) return Collections.emptyMap();
            if (normPattern.endsWith("/*")) {
                return matchWildcard(normPattern.substring(0, normPattern.length() - 2), path);
            }
            return matchSegments(normPattern.split("/", -1), path.split("/", -1));
        }

        private static Map<String, String> matchWildcard(String base, String path) {
            return path.equals(base) || path.startsWith(base + "/") ? Collections.emptyMap() : NO_MATCH;
        }

        /**
         * {@link #invoke} with the captured segments of {@code rawParams} percent-decoded. A malformed escape in one
         * of them ({@code %zz}, {@code %4}) is the client's error: 400, the handler does not run, and nothing is
         * logged, where the decoder's exception escaped the router with a WARNING and a stack trace (BUG-20261213-02).
         */
        private static Response invokeDecoded(Route route, Request request, Map<String, String> rawParams)
                throws Exception {
            if (rawParams.isEmpty()) return invoke(route, request, rawParams);
            LinkedHashMap<String, String> params = LinkedHashMap.newLinkedHashMap(rawParams.size());
            for (var e : rawParams.entrySet()) {
                String decoded = decodeSegment(e.getValue());
                if (decoded == null) {
                    return Response.builder()
                            .status(StatusCode.BAD_REQUEST)
                            .body("Malformed percent escape in the request path")
                            .build();
                }
                params.put(e.getKey(), decoded);
            }
            return invoke(route, request, Collections.unmodifiableMap(params));
        }

        /**
         * Segment by segment, on the path as it came: a literal segment is compared with the path's as a plain string
         * (RFC 3986 §6.2.1), and a {param} segment captures the raw path segment. The path is split first and a
         * capture decoded afterwards (RFC 3986 §2.4), only once the whole pattern matched and the route is chosen
         * ({@link #invokeDecoded}).
         */
        private static Map<String, String> matchSegments(String[] patternParts, String[] pathParts) {
            if (patternParts.length != pathParts.length) return NO_MATCH;
            Map<String, String> params = null;
            for (int i = 0; i < patternParts.length; i++) {
                var pp = patternParts[i];
                if (pp.startsWith("{") && pp.endsWith("}")) {
                    if (params == null) params = new LinkedHashMap<>();
                    params.put(pp.substring(1, pp.length() - 1), pathParts[i]);
                } else if (!pp.equals(pathParts[i])) {
                    return NO_MATCH;
                }
            }
            return params != null ? params : Collections.emptyMap();
        }

        /**
         * {@code segment} percent-decoded, or {@code null} when it holds a malformed escape ({@code %zz}, {@code %4}).
         */
        private static String decodeSegment(String segment) {
            if (segment.indexOf('%') < 0 && segment.indexOf('+') < 0) return segment;
            try {
                return URLDecoder.decode(segment, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException _) {
                return null;
            }
        }

        /**
         * Creates a Request wrapper that adds pathParams. Forwards everything
         * else (see {@link ForwardingRequest} for why hand-rolled wrappers are
         * forbidden here).
         */
        private static Request withPathParams(Request delegate, Map<String, String> pathParams) {
            return new ForwardingRequest() {
                @Override
                public Request delegate() {
                    return delegate;
                }

                @Override
                public Map<String, String> pathParams() {
                    return pathParams;
                }
            };
        }

        /**
         * {@code delegate} with {@code path} as its path, its path info and the path of its URI, built on the first
         * {@code uri()} call only: the scheme, authority and query of {@code delegate.uri()} are kept as they are.
         */
        private static Request withNormalizedPath(Request delegate, String path) {
            return new ForwardingRequest() {
                private URI uri;

                @Override
                public Request delegate() {
                    return delegate;
                }

                @Override
                public String path() {
                    return path;
                }

                @Override
                public String pathInfo() {
                    return path;
                }

                @Override
                public URI uri() {
                    if (uri == null) uri = withPath(delegate.uri(), path);
                    return uri;
                }
            };
        }

        /**
         * {@code handler} given the request its filters pass on, with the path, the path info and the URI of
         * {@code raw}, the request as it came: whatever else the filters put on it reaches the handler.
         */
        private static Handler withRawPathOf(Request raw, Handler handler) {
            return passed -> handler.handle(
                    passed.path().equals(raw.path())
                            ? passed
                            : new ForwardingRequest() {
                                @Override
                                public Request delegate() {
                                    return passed;
                                }

                                @Override
                                public String path() {
                                    return raw.path();
                                }

                                @Override
                                public String pathInfo() {
                                    return raw.pathInfo();
                                }

                                @Override
                                public URI uri() {
                                    return raw.uri();
                                }
                            });
        }

        /** {@code uri} with {@code path} as its raw path. */
        private static URI withPath(URI uri, String path) {
            var resolved = new StringBuilder();
            if (uri.getScheme() != null) resolved.append(uri.getScheme()).append(':');
            if (uri.getRawAuthority() != null) resolved.append("//").append(uri.getRawAuthority());
            resolved.append(path);
            if (uri.getRawQuery() != null) resolved.append('?').append(uri.getRawQuery());
            return URI.create(resolved.toString());
        }

        private static Request withMount(Request delegate, String mountPrefix, String originalPath) {
            String stripped = originalPath.substring(mountPrefix.length());
            if (stripped.isEmpty()) stripped = "/";
            final String mountedPath = stripped;
            return new ForwardingRequest() {
                @Override
                public Request delegate() {
                    return delegate;
                }

                @Override
                public String path() {
                    return mountedPath;
                }

                @Override
                public String contextPath() {
                    return mountPrefix;
                }

                @Override
                public String pathInfo() {
                    return mountedPath;
                }
            };
        }
    }

    private static String normalize(String pattern) {
        return (pattern.length() > 1 && pattern.endsWith("/")) ? pattern.substring(0, pattern.length() - 1) : pattern;
    }

    private static boolean isStaticPattern(String pattern) {
        return pattern.indexOf('{') < 0 && !pattern.endsWith("/*");
    }
}
