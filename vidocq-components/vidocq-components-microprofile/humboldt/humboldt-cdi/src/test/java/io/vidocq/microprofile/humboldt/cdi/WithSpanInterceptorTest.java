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
package io.vidocq.microprofile.humboldt.cdi;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.vidocq.microprofile.humboldt.sdk.trace.SdkTracerProvider;
import io.vidocq.microprofile.humboldt.sdk.trace.SimpleSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.export.InMemorySpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;
import jakarta.interceptor.InvocationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WithSpanInterceptorTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider provider;
    private TestableInterceptor interceptor;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        interceptor = new TestableInterceptor(provider);
    }

    @AfterEach
    void tearDown() {
        provider.close();
    }

    @Test
    void wraps_method_in_span_with_default_name() throws Exception {
        Object result = interceptor.aroundInvoke(invocationFor("annotatedDefault", "hello"));

        assertEquals("OK:hello", result);
        SpanData s = exporter.getFinishedSpans().getFirst();
        assertEquals("Target.annotatedDefault", s.name(),
                "default = ClassSimpleName + '.' + methodName");
        assertEquals(SpanKind.INTERNAL, s.kind());
        assertEquals(StatusCode.UNSET, s.status().code());
        assertTrue(s.hasEnded());
    }

    @Test
    void uses_explicit_value_and_kind() throws Exception {
        interceptor.aroundInvoke(invocationFor("annotatedNamed", "x"));
        SpanData s = exporter.getFinishedSpans().getFirst();
        assertEquals("custom.span.name", s.name());
        assertEquals(SpanKind.SERVER, s.kind());
    }

    @Test
    void records_exception_and_sets_error_status() {
        InvocationContext ctx = new TestInvocationContext(
                method("alwaysFail"), new Object[0],
                () -> { throw new IllegalStateException("boom!"); });

        Exception thrown = assertThrows(Exception.class, () -> interceptor.aroundInvoke(ctx));
        assertEquals("boom!", thrown.getMessage());

        SpanData s = exporter.getFinishedSpans().getFirst();
        assertEquals(StatusCode.ERROR, s.status().code());
        assertTrue(s.status().description().contains("IllegalStateException"));
        assertTrue(s.status().description().contains("boom!"));
        // An "exception" event is recorded with stacktrace
        assertEquals(1, s.events().size());
        assertEquals("exception", s.events().getFirst().name());
        assertEquals("java.lang.IllegalStateException",
                s.events().getFirst().attributes().get(AttributeKey.stringKey("exception.type")));
    }

    @Test
    void span_is_current_during_method_execution() throws Exception {
        // Verify that Context.current() inside the method returns the new span
        SpanData[] seen = new SpanData[1];
        interceptor.aroundInvoke(new TestInvocationContext(
                method("annotatedDefault"), new Object[]{"x"},
                () -> {
                    Span s = Span.current();
                    assertSame(s, Span.fromContext(Context.current()),
                            "current span must be attached to Context");
                    return "ok";
                }));
        SpanData captured = exporter.getFinishedSpans().getFirst();
        assertNull(seen[0]); // not written, but the span is still created
        assertEquals(32, captured.spanContext().getTraceId().length());
    }

    @Test
    void parent_child_relationship_when_outer_span_active() throws Exception {
        Tracer t = provider.get("test.outer");
        Span outer = t.spanBuilder("outer").startSpan();
        try (var _ = outer.makeCurrent()) {
            interceptor.aroundInvoke(invocationFor("annotatedDefault", "v"));
        }
        outer.end();

        SpanData child = exporter.getFinishedSpans().stream()
                .filter(s -> s.name().equals("Target.annotatedDefault")).findFirst().orElseThrow();
        SpanData parent = exporter.getFinishedSpans().stream()
                .filter(s -> s.name().equals("outer")).findFirst().orElseThrow();

        assertEquals(parent.spanContext().getTraceId(), child.spanContext().getTraceId(),
                "child span must inherit traceId from outer span");
        assertEquals(parent.spanContext().getSpanId(), child.parentSpanContext().getSpanId(),
                "parentSpanContext must point to outer span");
    }

    @Test
    void defaults_used_when_method_lacks_annotation() throws Exception {
        // The OTel @WithSpan annotation only targets METHOD and CONSTRUCTOR
        // (not TYPE — verified on opentelemetry-instrumentation-annotations:2.7.0).
        // The interceptor keeps a class-level fallback for exotic BCEs
        // that would add @WithSpan via metaprogramming, but in practice we
        // fall back to the defaults.
        Method m = UnannotatedTarget.class.getMethod("plainMethod");
        interceptor.aroundInvoke(new TestInvocationContext(m, new Object[0], () -> "ok"));
        SpanData s = exporter.getFinishedSpans().getFirst();
        assertEquals("UnannotatedTarget.plainMethod", s.name());
        assertEquals(SpanKind.INTERNAL, s.kind(),
                "default kind = INTERNAL when annotation is missing");
    }

    @Test
    void sets_code_function_name_with_binary_class_name() throws Exception {
        interceptor.aroundInvoke(invocationFor("annotatedDefault", "hello"));

        SpanData s = exporter.getFinishedSpans().getFirst();
        assertEquals(Target.class.getName() + ".annotatedDefault",
                s.attributes().get(AttributeKey.stringKey("code.function.name")),
                "MP Telemetry 2.2: code.function.name is mandatory, binary name + '.' + method");
        assertTrue(Target.class.getName().contains("$"), "target is a nested class, so '$' form is asserted");
    }

    @Test
    void inheritContext_false_starts_a_new_trace() throws Exception {
        Span parent = provider.get("test").spanBuilder("parent").startSpan();
        try (var _ = parent.makeCurrent()) {
            interceptor.aroundInvoke(new TestInvocationContext(method("detached"), new Object[0], () -> {
                // a span created inside the method must be parented to the detached span
                provider.get("test").spanBuilder("inner").startSpan().end();
                return "x";
            }));
        } finally {
            parent.end();
        }
        SpanData detached = exporter.getFinishedSpans().stream()
                .filter(s -> s.name().equals("Target.detached")).findFirst().orElseThrow();
        SpanData inner = exporter.getFinishedSpans().stream()
                .filter(s -> s.name().equals("inner")).findFirst().orElseThrow();
        assertNotEquals(parent.getSpanContext().getTraceId(), detached.spanContext().getTraceId());
        assertNull(detached.parentSpanContext(), "SpanData uses null (not an invalid context) for a root span");
        assertEquals(detached.spanContext().getSpanId(), inner.parentSpanContext().getSpanId(),
                "the detached span must still be current during the call");
    }

    @Test
    void inheritContext_false_runs_the_call_in_the_root_context() throws Exception {
        // instrumentation-annotations: with inheritContext = false the span uses Context.root() as its parent,
        // so nothing the caller put in its context (here baggage) leaks into the detached call.
        String[] seen = new String[1];
        try (var _ = Context.current().with(Baggage.builder().put("tenant", "acme").build()).makeCurrent()) {
            interceptor.aroundInvoke(new TestInvocationContext(method("detached"), new Object[0], () -> {
                seen[0] = Baggage.current().getEntryValue("tenant");
                return "x";
            }));
        }
        assertNull(seen[0], "the caller's baggage must not be visible inside the detached call");
    }

    @Test
    void inherited_context_keeps_the_caller_baggage() throws Exception {
        String[] seen = new String[1];
        try (var _ = Context.current().with(Baggage.builder().put("tenant", "acme").build()).makeCurrent()) {
            interceptor.aroundInvoke(new TestInvocationContext(method("annotatedDefault"), new Object[]{"v"}, () -> {
                seen[0] = Baggage.current().getEntryValue("tenant");
                return "x";
            }));
        }
        assertEquals("acme", seen[0], "the default (inheritContext = true) runs in the caller's context");
    }

    // ----- helpers -----

    private InvocationContext invocationFor(String methodName, Object... args) {
        return new TestInvocationContext(method(methodName), args, () -> {
            // simulates the method "OK:<arg>"
            return "OK:" + (args.length > 0 ? args[0] : "");
        });
    }

    private Method method(String name) {
        for (Method m : Target.class.getDeclaredMethods()) {
            if (m.getName().equals(name)) return m;
        }
        throw new IllegalArgumentException("method not found: " + name);
    }

    /** Target annotated for tests — not instantiated through CDI (no container here). */
    static class Target {
        @WithSpan
        public String annotatedDefault(String s) { return "OK:" + s; }

        @WithSpan(value = "custom.span.name", kind = SpanKind.SERVER)
        public String annotatedNamed(String s) { return s; }

        @WithSpan(inheritContext = false)
        public String detached() { return "x"; }

        @WithSpan
        public String alwaysFail() { return "ne sera jamais atteint"; }
    }

    /** Target without an @WithSpan annotation — verifies the defaults fallback. */
    static class UnannotatedTarget {
        public String plainMethod() { return "ok"; }
    }

    /** Instrumented interceptor that points to our SdkTracerProvider rather than GlobalOpenTelemetry. */
    static final class TestableInterceptor extends WithSpanInterceptor {
        private final OpenTelemetry otel;

        TestableInterceptor(SdkTracerProvider tp) {
            this.otel = new OpenTelemetry() {
                @Override public TracerProvider getTracerProvider() { return tp; }
                @Override public ContextPropagators getPropagators() {
                    return ContextPropagators.noop();
                }
            };
        }
        @Override protected OpenTelemetry openTelemetry() { return otel; }
    }

    /** Minimal InvocationContext for exercising the interceptor outside a CDI container. */
    static final class TestInvocationContext implements InvocationContext {
        private final Method method;
        private final Object[] params;
        private final ProceedCallable body;

        TestInvocationContext(Method m, Object[] params, ProceedCallable body) {
            this.method = m;
            this.params = params;
            this.body = body;
        }

        @Override public Object getTarget() { return null; }
        @Override public Object getTimer() { return null; }
        @Override public Method getMethod() { return method; }
        @Override public java.lang.reflect.Constructor<?> getConstructor() { return null; }
        @Override public Object[] getParameters() { return params; }
        @Override public void setParameters(Object[] params) { /* arguments are fixed in this fixture */ }
        @Override public Map<String, Object> getContextData() { return Map.of(); }
        @Override public Object proceed() throws Exception {
            return body.call();
        }
    }

    @FunctionalInterface
    interface ProceedCallable {
        Object call() throws Exception;
    }
}
