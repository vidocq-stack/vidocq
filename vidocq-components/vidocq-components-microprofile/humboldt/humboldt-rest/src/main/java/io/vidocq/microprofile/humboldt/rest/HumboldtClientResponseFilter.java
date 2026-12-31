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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;

/**
 * Symmetric counterpart to {@link HumboldtClientRequestFilter} — retrieves the span
 * started on the request side, sets {@code http.response.status_code} and moves the
 * OTel status to {@link StatusCode#ERROR} if the HTTP code is ≥ 400.
 *
 * <p><strong>Difference vs server</strong>: OTel HTTP semconv 1.27+ §4.3 states that a
 * CLIENT span is in ERROR for <em>any</em> 4xx or 5xx code (the caller failed to
 * obtain a correct response), whereas a SERVER span is only in ERROR from 5xx
 * (the server may legitimately respond with 4xx without it being its fault).</p>
 *
 * <p>Priority {@link Priorities#HEADER_DECORATOR} — symmetric with the request filter,
 * descending sort on the response side (JAX-RS §6.3) so it runs AFTER USER filters (5000),
 * just before returning the Response to the caller.</p>
 */
@Priority(Priorities.HEADER_DECORATOR)
public class HumboldtClientResponseFilter implements ClientResponseFilter {

    static final AttributeKey<Long> HTTP_RESPONSE_STATUS_CODE = AttributeKey.longKey("http.response.status_code");

    @Override
    public void filter(ClientRequestContext requestContext, ClientResponseContext responseContext) {
        Object spanObj = requestContext.getProperty(HumboldtClientRequestFilter.SPAN_PROPERTY);
        Object scopeObj = requestContext.getProperty(HumboldtClientRequestFilter.SCOPE_PROPERTY);
        if (!(spanObj instanceof Span span)) return;
        Object listener = requestContext.getProperty(HumboldtClientRequestFilter.FAILURE_LISTENER_PROPERTY);
        requestContext.removeProperty(HumboldtClientRequestFilter.FAILURE_LISTENER_PROPERTY);
        if (listener instanceof ClientCallFailureListener failure && !failure.claim()) {
            return; // already ended in error by the failure listener
        }

        int status = responseContext.getStatus();
        span.setAttribute(HTTP_RESPONSE_STATUS_CODE, (long) status);
        if (status >= 400) {
            span.setStatus(StatusCode.ERROR, "HTTP " + status);
        }
        try {
            if (scopeObj instanceof Scope scope) {
                scope.close();
            }
        } finally {
            span.end();
        }
        requestContext.removeProperty(HumboldtClientRequestFilter.SPAN_PROPERTY);
        requestContext.removeProperty(HumboldtClientRequestFilter.SCOPE_PROPERTY);
    }
}
