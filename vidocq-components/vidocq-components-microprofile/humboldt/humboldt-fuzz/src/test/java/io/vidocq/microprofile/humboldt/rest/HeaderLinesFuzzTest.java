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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.vidocq.microprofile.humboldt.propagator.w3c.W3CPropagators;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

/**
 * A header received on several lines reads as the one line that joins them with commas (RFC 9110, 5.3), and of two
 * {@code traceparent} lines the first counts. The lines of the input are the header lines.
 */
class HeaderLinesFuzzTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @DictionaryEntries({",", "=", ";", " ", "%", "k=v", "a=1;p=2,"})
    @FuzzTest
    void headerLines(byte[] input) {
        List<String> lines = Arrays.asList(new String(input, ISO_8859_1).split("\n", 9));
        String joined = String.join(",", lines);
        // past that length a single line is dropped whole, several are cut where the limit falls
        if (joined.length() > 8192) return;

        Context several = read(lines, List.of(TRACEPARENT, lines.getFirst()));
        Context one = read(List.of(joined), List.of(TRACEPARENT));

        assertEquals(Baggage.fromContext(one).asMap(), Baggage.fromContext(several).asMap(), joined);
        assertEquals(Span.fromContext(one).getSpanContext(), Span.fromContext(several).getSpanContext(), joined);
    }

    private static Context read(List<String> lines, List<String> parents) {
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.addAll("traceparent", parents);
        headers.addAll("tracestate", lines);
        headers.addAll("baggage", lines);
        ContainerRequestContext request = (ContainerRequestContext) Proxy.newProxyInstance(
                HeaderLinesFuzzTest.class.getClassLoader(), new Class<?>[] {ContainerRequestContext.class},
                (proxy, method, args) -> "getHeaders".equals(method.getName()) ? headers : null);
        return W3CPropagators.textMap().extract(Context.root(), request, HumboldtServerRequestFilter.HEADER_GETTER);
    }
}
