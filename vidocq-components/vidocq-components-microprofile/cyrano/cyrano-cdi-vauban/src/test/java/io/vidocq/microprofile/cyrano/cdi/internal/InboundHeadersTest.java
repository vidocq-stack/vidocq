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
package io.vidocq.microprofile.cyrano.cdi.internal;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What {@link CyranoCdiProviderInstantiator} gives a {@code ClientHeadersFactory} as inbound headers: those
 * {@link CyranoInboundHeadersFilter} saw in the same request, and none outside it (BUG-20261205-57).
 */
class InboundHeadersTest {

    private static final String TRACE = "X-Trace";

    private final CyranoCdiProviderInstantiator instantiator = new CyranoCdiProviderInstantiator();
    private final CyranoInboundHeadersFilter filter = new CyranoInboundHeadersFilter();

    private static MultivaluedMap<String, String> headers(String trace) {
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.putSingle(TRACE, trace);
        return headers;
    }

    /** The only method the filter calls is {@code getHeaders()}. */
    private static ContainerRequestContext request(MultivaluedMap<String, String> headers) {
        return (ContainerRequestContext) Proxy.newProxyInstance(InboundHeadersTest.class.getClassLoader(),
                new Class<?>[] {ContainerRequestContext.class}, (_, _, _) -> headers);
    }

    @Test
    void theHeadersAreThoseOfTheRequestAndEndWithIt() {
        try (VaubanContainer container = VaubanContainer.builder().build()) {
            container.requestContext().runInScope(() -> {
                filter.filter(request(headers("t1")));
                assertEquals(headers("t1"), instantiator.inboundHeaders());
            });
            assertEquals(Map.of(), instantiator.inboundHeaders(), "after the request");
            container.requestContext().runInScope(() -> assertEquals(Map.of(), instantiator.inboundHeaders(), "a request without filter"));
        }
    }

    @Test
    void aHeaderAFilterRemovesIsNotPropagated() {
        try (VaubanContainer container = VaubanContainer.builder().build()) {
            container.requestContext().runInScope(() -> {
                MultivaluedMap<String, String> headers = headers("t1");
                filter.filter(request(headers));
                headers.remove(TRACE);
                assertEquals(Map.of(), instantiator.inboundHeaders());
            });
        }
    }

    @Test
    void withoutARequestContextThereIsNoInboundHeader() {
        filter.filter(request(headers("no container")));
        assertEquals(Map.of(), instantiator.inboundHeaders());
        try (var _ = VaubanContainer.builder().build()) {
            filter.filter(request(headers("no request context")));
            assertEquals(Map.of(), instantiator.inboundHeaders());
        }
    }
}
