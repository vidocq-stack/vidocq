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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.filter.CassiniRequestContext;
import io.vidocq.jakartaee.cassini.internal.transport.CassiniHttpResponse;
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;

import java.io.IOException;
import java.io.PipedInputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Central implementation of {@link CassiniHttpAdapter} — routes each request
 * via {@link UriRouter} then invokes the resource method via {@link Invoker}.
 *
 * <p>Handles pre-matching filters (§6.6.1): they run BEFORE routing
 * and may abort the request or modify the verb/URI.</p>
 *
 * <p>Writes the result to the provided {@link CassiniHttpExchange} (status, headers,
 * body) so that the transport (Chappe, JDK...) only needs to read the collected
 * values after dispatch.</p>
 *
 * <p>SSE streaming case: if the {@code cassini.streaming_pis} attribute is set
 * on the exchange after invocation, the transport is responsible for writing
 * the body (chunked streaming) — {@code DefaultCassiniHttpAdapter} does not
 * write the body.</p>
 */
public final class DefaultCassiniHttpAdapter implements CassiniHttpAdapter {

    private static final System.Logger LOG =
            System.getLogger(DefaultCassiniHttpAdapter.class.getName());

    private static final String HEAD = "HEAD";
    private static final String OPTIONS = "OPTIONS";
    private static final String ALLOW = "Allow";

    private final UriRouter router;
    private final Invoker invoker;
    /** The counters of cassini#42, or {@code null} when the stack was built without them. */
    private final RequestStatistics statistics;

    public DefaultCassiniHttpAdapter(UriRouter router, Invoker invoker) {
        this(router, invoker, null);
    }

    DefaultCassiniHttpAdapter(UriRouter router, Invoker invoker, RequestStatistics statistics) {
        this.router = router;
        this.invoker = invoker;
        this.statistics = statistics;
        this.mayStream = router.routes().stream().anyMatch(DefaultCassiniHttpAdapter::mayStream);
    }

    /** Whether some route may open a streaming response; resolved once, from the routes. */
    private final boolean mayStream;

    /**
     * §11.1: a resource method with an {@code SseEventSink} parameter streams its events; a
     * sub-resource locator resolved at run time (§3.4.1) may lead to one.
     */
    private static boolean mayStream(ResourceMethod route) {
        if (route.dynamicLocator()) return true;
        for (Class<?> type : route.javaMethod().getParameterTypes()) {
            if (type == jakarta.ws.rs.sse.SseEventSink.class) return true;
        }
        return false;
    }

    @Override
    public boolean mayStream() {
        return mayStream;
    }

    /** A route matches the path for some verb: the request is this stack's, even when it answers 405. */
    @Override
    public boolean hasResourceAt(String routingPath) {
        return !router.methodsAllowedFor(routingPath).isEmpty();
    }

    @Override
    public CompletionStage<Void> dispatch(CassiniHttpExchange exchange) {
        final RequestStatistics stats = statistics;
        final long start = stats == null ? 0L : stats.begin();
        Error pending = null;
        try {
            // M2h: one request-scope binding per dispatch — all per-request
            // state (matched route, providers, base URI, SSE sink) lives in
            // the RequestScope instead of ThreadLocals.
            RequestScope.<Void, Exception>call(() -> {
                // The exchange is the request being processed from the first moment, not only once a route
                // matched: a 404, a 405, a 415 or a 406 is rendered with no match, and its response filters and
                // writer interceptors must still share the properties the filters set (CASSINI-007, CASSINI-053).
                Invoker.publishCurrent(null, exchange);
                int status = dispatchInternal(exchange);
                // Counted in here, as an int: carrying the status out would box it on every request.
                // end() is the last statement and does not throw, so the catch below never counts it twice.
                if (stats != null) stats.end(start, status);
                return null;
            });
        } catch (Exception e) {
            if (stats != null) stats.end(start, 500);
            // §3.3.4: no mapper handled the failure. The log keeps its message and stack trace; the client gets a
            // bare 500, as from the transports, because a message may carry SQL, file paths or request values
            // (CWE-209, CASSINI-046).
            LOG.log(System.Logger.Level.ERROR, "Cassini dispatch error", e);
            exchange.setStatus(500);
        } catch (Error e) { // NOSONAR java:S1181 - rethrown at once: only noted, for RequestCompletion to keep it first
            pending = e;
            throw e;
        } finally {
            // The last word, on every path (a match, a 404, a mapped or unmapped failure, an async response
            // resumed elsewhere): the entity is written and the dispatch thread is the one that ran the filters.
            // An Error in flight is handed over, so that a failing action cannot replace it.
            RequestCompletion.run(exchange, pending);
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Routes and answers one request; returns the status written to the exchange. */
    @SuppressWarnings("ReferenceEquality") // whether a filter replaced the exchange object: identity
    private int dispatchInternal(CassiniHttpExchange exchange) throws Exception {
        // The parameters of the query string are counted before anything splits it, the pre-matching filters among
        // them: every reader split it whole, with no bound (vidocq-security-scans#116).
        try {
            FormDecoder.checkQueryParameters(exchange.requestUriRaw());
        } catch (jakarta.ws.rs.WebApplicationException tooMany) {
            CassiniHttpResponse refused = invoker.renderThrowable(tooMany, exchange);
            applyResponse(refused, exchange);
            return refused.status();
        }
        String method = exchange.method();
        String verb = method == null ? "GET" : method;
        String path = exchange.routingPath();
        CassiniHttpExchange filtered = exchange;

        // §6.6.1: pre-matching filters run BEFORE routing → if one calls
        // abortWith(), return directly without attempting to match a route
        // (otherwise a non-existent path would 404 even if a filter would
        // have short-circuited).
        if (!invoker.filters().preMatching().isEmpty()) {
            Invoker.PreMatchResult preMatched = invoker.runPreMatching(exchange);
            CassiniHttpResponse aborted = preMatched.response();
            if (aborted != null) {
                applyResponse(aborted, exchange);
                return aborted.status();
            }
            // §6.6.1: if a pre-matching filter called setMethod /
            // setRequestUri, route the mutated values; the rest of the request reads
            // what the filters changed (CASSINI-056), relative to the base URI a filter set (CASSINI-059).
            // A filter that set no request URI leaves the transport's routing path: routing on the path of the
            // URI instead made a pre-matching filter change the resource a request reaches (vidocq-security-scans#112).
            CassiniRequestContext ctx = preMatched.ctx();
            if (ctx != null) {
                if (ctx.currentMethod() != null) verb = ctx.currentMethod();
                filtered = ctx.filteredExchange();
                if (filtered != exchange) path = filtered.routingPath();
            }
        }

        CassiniHttpResponse out = respond(verb, path, filtered);
        applyResponse(out, exchange);
        return out.status();
    }

    private CassiniHttpResponse respond(String verb, String path, CassiniHttpExchange exchange) throws Exception {
        // RFC 3986 §5.2.4: what is in front of Cassini resolves a dot segment before it maps the request and decides
        // on its security constraints, where a template variable would match it as it is: refused before any route
        // is tried, after the pre-matching filters, which may give another path (vidocq-security-scans#124).
        if (DotSegments.in(path)) {
            return invoker.renderThrowable(
                    new jakarta.ws.rs.BadRequestException("A segment of the request path is a dot segment"), exchange);
        }
        List<MatchResult> candidates = router.matchAll(verb, path);
        if (candidates.isEmpty()) return noRoute(verb, path, exchange);
        MatchResult first = candidates.get(0);
        CassiniHttpResponse out;
        try {
            out = invoker.invoke(candidates, exchange);
        } catch (RuntimeException failure) {
            if (!targetIsNoUri(exchange)) throw failure;
            return invoker.renderThrowable(new jakarta.ws.rs.BadRequestException("The request target is no URI"),
                    exchange);
        }
        // §3.3.5: HEAD invoked on a @GET method → the headers without the body.
        if (HEAD.equals(verb) && !HEAD.equals(first.method().httpMethod())) {
            return withoutBody(out);
        }
        return out;
    }

    /**
     * Whether the request target is no URI, so that the transport cannot give the request URI: Chappe accepts a
     * target holding {@code |}, {@code {}} or a bad {@code %} escape, and its {@code Request.uri()} throws once a query
     * parameter, a matrix parameter or {@code UriInfo} asks for it. That is the client's fault, a 400 through a
     * {@link jakarta.ws.rs.BadRequestException}, where it was a 500 and an ERROR stack trace
     * (vidocq-security-scans#141). Asked only once a request failed: the URI is built when something needs it.
     */
    private static boolean targetIsNoUri(CassiniHttpExchange exchange) {
        try {
            exchange.requestUri();
            return false;
        } catch (IllegalArgumentException _) {
            return true;
        }
    }

    /** No route for this verb and path: 404 when no verb has one, 405 otherwise (§3.7.2), through
     *  a WebApplicationException so that an ExceptionMapper can intercept it, then the global
     *  response filters (§6.7.1, CASSINI-053); OPTIONS answers 200 with the Allow header (§3.3.5), through the
     *  global response filters too (CASSINI-058). */
    private CassiniHttpResponse noRoute(String verb, String path, CassiniHttpExchange exchange) throws IOException {
        List<String> allowed = router.methodsAllowedFor(path);
        if (allowed.isEmpty()) {
            return invoker.renderThrowable(
                    new jakarta.ws.rs.NotFoundException("No resource matches " + RequestText.excerpt(verb) + " "
                            + RequestText.excerpt(path)), exchange);
        }
        if (!OPTIONS.equals(verb)) {
            var r405 = jakarta.ws.rs.core.Response.status(405)
                    .header(ALLOW, String.join(", ", allowed)).build();
            return invoker.renderThrowable(new jakarta.ws.rs.WebApplicationException(r405), exchange);
        }
        return invoker.renderUnmatched(Invoker.automaticOptionsAnswer(allowed), exchange);
    }

    private static CassiniHttpResponse withoutBody(CassiniHttpResponse out) {
        var b = CassiniHttpResponse.builder().status(out.status()).body(new byte[0]);
        for (var e : out.headers().entrySet()) {
            for (String v : e.getValue()) b.header(e.getKey(), v);
        }
        return b.build();
    }

    private static void applyResponse(CassiniHttpResponse out, CassiniHttpExchange exchange)
            throws IOException {
        exchange.setStatus(out.status());
        // Handed over: the response is not used after this, so a transport may keep the map.
        exchange.putResponseHeaders(out.headers());

        // SSE streaming: if the transport has already sent headers+body in streaming mode,
        // the cassini.streaming_pis attribute is set — do not overwrite the body.
        PipedInputStream streamingPis =
                (PipedInputStream) exchange.getAttribute("cassini.streaming_pis");
        if (streamingPis != null) return;

        int length = out.bodyLength();
        if (length > 0) {
            // In one call, the entity buffer as it is: the transport may keep it rather than copy it.
            exchange.writeResponseBody(out.bodyArray(), 0, length);
        }
    }
}
