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
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.vidocq.microprofile.humboldt.propagator.w3c.W3CPropagators;
import io.vidocq.microprofile.humboldt.sdk.trace.SdkTracerProvider;
import io.vidocq.microprofile.humboldt.sdk.trace.SimpleSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.export.InMemorySpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerRequest;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerResponse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A request target that {@link java.net.URI} refuses (a bar, a brace, a bad percent escape) is served as it
 * is without Humboldt: the request filter does not turn it into a failure of the request.
 */
class InvalidRequestTargetTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider provider;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(new OpenTelemetry() {
            @Override public TracerProvider getTracerProvider() { return provider; }
            @Override public ContextPropagators getPropagators() { return W3CPropagators.get(); }
            @Override public MeterProvider getMeterProvider() { return MeterProvider.noop(); }
        });
    }

    @AfterEach
    void tearDown() {
        GlobalOpenTelemetry.resetForTest();
        provider.close();
    }

    @Test
    void a_request_uri_that_does_not_parse_does_not_fail_the_request() {
        UriInfo uriInfo = JaxRsFakes.proxy(UriInfo.class, (m, _) -> switch (m.getName()) {
            case "getBaseUri" -> URI.create("http://localhost:8080/");
            case "getPath" -> "hello";
            case "getRequestUri" -> throw new IllegalArgumentException("Illegal character in path at index 6");
            default -> JaxRsFakes.defaultFor(m);
        });
        ContainerRequestContext req = containerRequest("GET", uriInfo);

        assertDoesNotThrow(() -> new HumboldtServerRequestFilter().filter(req));
        new HumboldtServerResponseFilter().filter(req, containerResponse(200));

        SpanData span = exporter.getFinishedSpans().getFirst();
        assertEquals("GET /hello", span.name());
        assertEquals("/hello", span.attributes().get(HumboldtServerRequestFilter.URL_PATH));
        assertEquals("http", span.attributes().get(HumboldtServerRequestFilter.URL_SCHEME));
        assertNull(span.attributes().get(HumboldtServerRequestFilter.URL_QUERY));
    }

    @Test
    void without_a_base_uri_either_the_span_goes_without_the_server_attributes() {
        UriInfo uriInfo = JaxRsFakes.proxy(UriInfo.class, (m, _) -> switch (m.getName()) {
            case "getBaseUri" -> null;
            case "getPath" -> "hello";
            case "getRequestUri" -> throw new IllegalArgumentException("Illegal character in path at index 6");
            default -> JaxRsFakes.defaultFor(m);
        });
        ContainerRequestContext req = containerRequest("GET", uriInfo);

        assertDoesNotThrow(() -> new HumboldtServerRequestFilter().filter(req));
        new HumboldtServerResponseFilter().filter(req, containerResponse(200));

        SpanData span = exporter.getFinishedSpans().getFirst();
        assertEquals("GET /hello", span.name());
        assertNull(span.attributes().get(HumboldtServerRequestFilter.URL_SCHEME));
        assertNull(span.attributes().get(HumboldtServerRequestFilter.SERVER_ADDRESS));
        assertNull(span.attributes().get(HumboldtServerRequestFilter.SERVER_PORT));
    }
}
