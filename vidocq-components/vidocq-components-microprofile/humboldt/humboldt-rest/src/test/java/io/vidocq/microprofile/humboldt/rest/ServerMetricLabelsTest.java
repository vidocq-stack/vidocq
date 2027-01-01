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
import io.opentelemetry.api.common.Attributes;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerRequest;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerResponse;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.uriInfo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The labels of {@code http.server.request.duration} come from a bounded set: a request target chooses neither the
 * {@code url.scheme} nor, without a matched resource, the {@code http.route} of a series.
 */
class ServerMetricLabelsTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider provider;
    private final List<Attributes> histogramRecords = new ArrayList<>();

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        MeterProvider meters = JaxRsFakes.recordingMeterProvider(histogramRecords);
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(new OpenTelemetry() {
            @Override public TracerProvider getTracerProvider() { return provider; }
            @Override public ContextPropagators getPropagators() { return W3CPropagators.get(); }
            @Override public MeterProvider getMeterProvider() { return meters; }
        });
    }

    @AfterEach
    void tearDown() {
        GlobalOpenTelemetry.resetForTest();
        provider.close();
    }

    @Test
    void a_scheme_that_is_neither_http_nor_https_is_on_no_series_and_no_span() {
        for (String scheme : List.of("zz1", "zz2", "gopher", "ftp")) {
            serve(URI.create(scheme + "://h/"), URI.create(scheme + "://h/hello"));
        }

        assertEquals(4, histogramRecords.size());
        for (Attributes recorded : histogramRecords) {
            assertNull(recorded.get(HumboldtServerResponseFilter.URL_SCHEME));
        }
        for (SpanData span : exporter.getFinishedSpans()) {
            assertNull(span.attributes().get(HumboldtServerRequestFilter.URL_SCHEME));
        }
    }

    @Test
    void http_and_https_are_recorded_in_lower_case() {
        serve(URI.create("HTTPS://h/"), URI.create("HTTPS://h/hello"));
        serve(URI.create("Http://h/"), URI.create("Http://h/hello"));

        assertEquals("https", histogramRecords.get(0).get(HumboldtServerResponseFilter.URL_SCHEME));
        assertEquals("http", histogramRecords.get(1).get(HumboldtServerResponseFilter.URL_SCHEME));
    }

    @Test
    void the_path_of_a_request_without_a_matched_resource_is_not_a_route_label() {
        serve(URI.create("http://localhost/"), URI.create("http://localhost/hello"));

        assertNull(histogramRecords.getFirst().get(HumboldtServerResponseFilter.HTTP_ROUTE));
        assertEquals("GET /hello", exporter.getFinishedSpans().getFirst().name(),
                "the span keeps naming the request by its path");
    }

    private void serve(URI base, URI requestUri) {
        HumboldtServerRequestFilter filter = new HumboldtServerRequestFilter();
        ContainerRequestContext req = containerRequest("GET", uriInfo(base, "hello", requestUri));
        filter.filter(req);
        new HumboldtServerResponseFilter().filter(req, containerResponse(200));
    }
}
