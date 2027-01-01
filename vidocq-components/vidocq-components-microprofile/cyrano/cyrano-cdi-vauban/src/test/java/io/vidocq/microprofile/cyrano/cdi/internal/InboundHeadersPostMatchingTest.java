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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import java.lang.reflect.Proxy;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A header that a filter bound after the resource was matched removes or replaces is not the header the clients called
 * by the resource propagate: the post-matching request context owns a copy of the headers, and the snapshot of the
 * pre-matching one did not follow it.
 */
class InboundHeadersPostMatchingTest {

    private static final String TOKEN = "X-Token";

    private final CyranoCdiProviderInstantiator instantiator = new CyranoCdiProviderInstantiator();

    private static MultivaluedMap<String, String> headers(String token) {
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.putSingle(TOKEN, token);
        return headers;
    }

    private static ContainerRequestContext request(MultivaluedMap<String, String> headers) {
        return (ContainerRequestContext) Proxy.newProxyInstance(InboundHeadersPostMatchingTest.class.getClassLoader(),
                new Class<?>[] {ContainerRequestContext.class}, (_, _, _) -> headers);
    }

    @Test
    void aHeaderAPostMatchingFilterRemovesIsNotPropagated() {
        try (VaubanContainer container = VaubanContainer.builder().build()) {
            container.requestContext().runInScope(() -> {
                // Pre-matching: the headers as they came.
                new CyranoInboundHeadersFilter().filter(request(headers("from-the-client")));
                // Post-matching: the context owns a copy; a filter of the application removes the header from it.
                MultivaluedMap<String, String> copy = headers("from-the-client");
                copy.remove(TOKEN);
                new CyranoInboundHeadersPostMatchingFilter().filter(request(copy));
                assertEquals(Map.of(), instantiator.inboundHeaders());
            });
        }
    }

    @Test
    void aHeaderAPostMatchingFilterReplacesIsPropagatedAsReplaced() {
        try (VaubanContainer container = VaubanContainer.builder().build()) {
            container.requestContext().runInScope(() -> {
                new CyranoInboundHeadersFilter().filter(request(headers("from-the-client")));
                new CyranoInboundHeadersPostMatchingFilter().filter(request(headers("from-a-filter")));
                assertEquals(headers("from-a-filter"), instantiator.inboundHeaders());
            });
        }
    }
}
