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
package io.vidocq.microprofile.humboldt.rest;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;

import java.net.URI;

/**
 * {@link ClientRequestFilter} that starts a {@link SpanKind#CLIENT} span for each
 * outgoing HTTP request, sets the OTel HTTP semantic conventions 1.27+ attributes
 * applicable on the client side, and injects the W3C {@code traceparent} into the
 * outgoing headers for distributed propagation.
 *
 * <p>Attributes set on the span:</p>
 * <ul>
 *   <li>{@code http.request.method} — GET/POST/...</li>
 *   <li>{@code url.full} — full request URL (without fragment)</li>
 *   <li>{@code server.address} — host from the request URI</li>
 *   <li>{@code server.port} — port from the request URI (omitted if standard port for the scheme)</li>
 * </ul>
 *
 * <p>Span name: {@code "<METHOD>"} (e.g., {@code "GET"}), in line with the OTel HTTP
 * client semconv which does not template the route on the client side (the full URL
 * is sufficient; the pattern is only known server-side via {@code @Path}).</p>
 *
 * <p>The span is stored in the {@link ClientRequestContext} properties for retrieval by
 * {@link HumboldtClientResponseFilter}, which ends it; a call that gets no response ends it through the
 * {@link #FAILURE_LISTENER_PROPERTY} listener, in error, when the client is a Vidocq one (Vidocq/vidocq#686).
 * No scope is held across the call: only the
 * header injection needs the span as the current one, the filter injects from the context it builds, and a call
 * that gets no response (timeout, connection error, interrupt) never runs the response filter — a scope left
 * attached on the calling thread would then be found by the next scope closed on that thread, as an
 * attach/detach order mismatch (BUG-20261102-01).</p>
 *
 * <p>Priority {@link Priorities#HEADER_DECORATOR} (3000) — runs after authentication
 * filters (1000) so that the span covers the auth header cost, but before USER
 * application filters (5000) that might mutate the URI.</p>
 */
@Priority(Priorities.HEADER_DECORATOR)
public class HumboldtClientRequestFilter implements ClientRequestFilter {

    public static final String SPAN_PROPERTY = "io.vidocq.microprofile.humboldt.rest.client.span";
    /**
     * Property under which a scope used to be stored; the filter no longer holds one, the response filter still
     * closes a scope found under it.
     */
    public static final String SCOPE_PROPERTY = "io.vidocq.microprofile.humboldt.rest.client.scope";
    /**
     * Request property under which the filter leaves a {@code java.util.function.Consumer<Throwable>} that ends the
     * span in error: the Vidocq REST clients call it for a call that ends before its response filters ran, which
     * Jakarta REST has no callback for (Vidocq/vidocq#686). Same value as Cyrano's
     * {@code io.vidocq.microprofile.cyrano.spi.Cyrano.CALL_FAILURE_LISTENER_PROPERTY}, which this module does not depend on.
     */
    public static final String FAILURE_LISTENER_PROPERTY = "io.vidocq.rest.client.failure-listener";

    static final AttributeKey<String> HTTP_REQUEST_METHOD = AttributeKey.stringKey("http.request.method");
    static final AttributeKey<String> URL_FULL = AttributeKey.stringKey("url.full");
    static final AttributeKey<String> SERVER_ADDRESS = AttributeKey.stringKey("server.address");
    static final AttributeKey<Long> SERVER_PORT = AttributeKey.longKey("server.port");
    static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    /**
     * {@link TextMapSetter} that writes the W3C headers ({@code traceparent}, {@code tracestate},
     * {@code baggage}) into the mutable {@link jakarta.ws.rs.core.MultivaluedMap} of the request
     * context. Replaces any existing value (putSingle) to honour the
     * "one trace per request" semantics.
     */
    private static final TextMapSetter<ClientRequestContext> HEADER_SETTER = (carrier, key, value) -> {
        if (carrier != null) carrier.getHeaders().putSingle(key, value);
    };

    @Override
    public void filter(ClientRequestContext requestContext) {
        OpenTelemetry otel = openTelemetry();
        Tracer tracer = otel.getTracer("io.vidocq.microprofile.humboldt.rest.client");
        String method = requestContext.getMethod();
        URI uri = requestContext.getUri();

        SpanBuilder spanBuilder = tracer.spanBuilder(method)
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute(HTTP_REQUEST_METHOD, method)
                .setAttribute(URL_FULL, sanitize(uri));

        String host = uri.getHost();
        if (host != null) spanBuilder.setAttribute(SERVER_ADDRESS, host);
        int port = uri.getPort();
        if (port > 0 && !isDefaultPort(uri.getScheme(), port)) {
            spanBuilder.setAttribute(SERVER_PORT, (long) port);
        }

        Span span = spanBuilder.startSpan();
        Context withSpan = Context.current().with(span);

        // Propagation: uses the Humboldt global TextMapPropagator. Includes W3C
        // (TraceContext + Baggage) by default + custom propagators declared via SPI
        // ConfigurablePropagatorProvider (MP Telemetry §3.3 / cluster D).
        TextMapPropagator propagator = otel.getPropagators().getTextMapPropagator();
        propagator.inject(withSpan, requestContext, HEADER_SETTER);

        requestContext.setProperty(SPAN_PROPERTY, span);
        requestContext.setProperty(FAILURE_LISTENER_PROPERTY, new ClientCallFailureListener(span, requestContext));
    }

    /**
     * Returns the URL stripped of the fragment (never transmitted over the wire) and
     * of any userinfo — OTel best practices (RFC 7235 §5.1.2 + GDPR: no credentials
     * in plain text in trace attributes).
     */
    private String sanitize(URI uri) {
        if (uri.getUserInfo() == null && uri.getFragment() == null) {
            return uri.toString();
        }
        try {
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
                    uri.getPath(), uri.getQuery(), null).toString();
        } catch (Exception _) {
            return uri.toString();
        }
    }

    private static boolean isDefaultPort(String scheme, int port) {
        if (scheme == null) return false;
        return ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
    }

    /** Overridable for tests without GlobalOpenTelemetry. */
    protected OpenTelemetry openTelemetry() {
        return GlobalOpenTelemetry.get();
    }
}
