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
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that leaves without its response filters (a stream, an error outside the resource method) must not leave
 * its context on the thread for the next request that thread serves.
 */
class ServerContextLeakTest {

    private static final String REQUEST_COMPLETED = "io.vidocq.cassini.requestCompleted";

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
    void the_end_of_the_request_closes_the_scope_and_ends_the_span_when_no_response_filter_ran() {
        Context before = Context.current();
        ContainerRequestContext req = request();

        new HumboldtServerRequestFilter().filter(req);
        assertNotEquals(before, Context.current(), "the server span is current while the request runs");

        Runnable completed = assertInstanceOf(Runnable.class, req.getProperty(REQUEST_COMPLETED));
        completed.run();

        assertSame(before, Context.current(), "the thread is left as it was found");
        assertEquals(1, exporter.getFinishedSpans().size(), "the span is ended, so exported");
    }

    @Test
    void the_end_of_the_request_does_nothing_after_the_response_filter() {
        Context before = Context.current();
        ContainerRequestContext req = request();

        new HumboldtServerRequestFilter().filter(req);
        new HumboldtServerResponseFilter().filter(req, containerResponse(200));
        ((Runnable) req.getProperty(REQUEST_COMPLETED)).run();

        assertSame(before, Context.current());
        assertEquals(1, exporter.getFinishedSpans().size(), "the span is ended once");
    }

    @Test
    void an_action_another_filter_registered_still_runs() {
        ContainerRequestContext req = request();
        List<String> order = new ArrayList<>();
        req.setProperty(REQUEST_COMPLETED, (Runnable) () -> order.add("other"));

        new HumboldtServerRequestFilter().filter(req);
        ((Runnable) req.getProperty(REQUEST_COMPLETED)).run();

        assertEquals(List.of("other"), order);
        assertEquals(1, exporter.getFinishedSpans().size());
    }

    @Test
    void a_context_left_on_the_thread_is_neither_the_parent_nor_the_baggage_of_the_next_request() {
        Span stale = provider.get("test").spanBuilder("stale").startSpan();
        Baggage staleBaggage = Baggage.builder().put("user", "someone").build();
        ContainerRequestContext req = request();

        try (var _ = Context.root().with(stale).with(staleBaggage).makeCurrent()) {
            new HumboldtServerRequestFilter().filter(req);
            Span server = Span.current();
            assertNotEquals(stale.getSpanContext().getTraceId(), server.getSpanContext().getTraceId());
            assertTrue(Baggage.current().isEmpty(), "no baggage the request did not send");
            ((Runnable) req.getProperty(REQUEST_COMPLETED)).run();
        }

        SpanData span = exporter.getFinishedSpans().getFirst();
        assertTrue(span.parentSpanContext() == null || !span.parentSpanContext().isValid(), "a new trace: no parent");
    }

    private static ContainerRequestContext request() {
        return containerRequest("GET", uriInfo(URI.create("http://localhost/"), "hello",
                URI.create("http://localhost/hello")));
    }
}
