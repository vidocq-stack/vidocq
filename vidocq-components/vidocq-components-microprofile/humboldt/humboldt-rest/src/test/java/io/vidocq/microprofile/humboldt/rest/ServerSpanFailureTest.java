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
import io.opentelemetry.api.trace.StatusCode;
import io.vidocq.microprofile.humboldt.sdk.trace.SdkTracerProvider;
import io.vidocq.microprofile.humboldt.sdk.trace.SimpleSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.data.EventData;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.export.InMemorySpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End to end, on a Cassini server with Humboldt's providers: a request whose body the client got wrong is a bare 400,
 * with no error in the log, while its SERVER span carries the failure; a resource method that throws is a bare 500,
 * logged once, its exception on a SERVER span in error.
 */
class ServerSpanFailureTest {

    private static final AttributeKey<Long> STATUS = AttributeKey.longKey("http.response.status_code");
    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");

    /** The failure of a JSON parser that meets a body that is not JSON. */
    public static final class MalformedJsonException extends RuntimeException {
        public MalformedJsonException(String message) {
            super(message);
        }
    }

    /** A JSON body, read by {@link JsonReader}. */
    public record Order(String text) { }

    /** Reads an {@link Order} from a JSON object, and fails on anything else as a JSON parser does, quoting the value. */
    @Provider
    @Consumes(MediaType.APPLICATION_JSON)
    public static final class JsonReader implements MessageBodyReader<Order> {
        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Order.class;
        }

        @Override
        public Order readFrom(Class<Order> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                              MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws IOException {
            String text = new String(entityStream.readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!text.startsWith("{") || !text.endsWith("}")) {
                throw new MalformedJsonException("Unexpected character at offset 0: " + text); // a binder quotes the value
            }
            return new Order(text);
        }
    }

    /** The failure of an XML parser, which a reader wraps in an {@link IOException} as an XML reader does. */
    public static final class MalformedXmlException extends RuntimeException {
        public MalformedXmlException(String message) {
            super(message);
        }
    }

    /** An XML body, read by {@link XmlReader}. */
    public record Note(String text) { }

    /** Fails on any body as an XML reader does on a malformed one: an {@link IOException} with the parser's cause. */
    @Provider
    @Consumes(MediaType.APPLICATION_XML)
    public static final class XmlReader implements MessageBodyReader<Note> {
        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Note.class;
        }

        @Override
        public Note readFrom(Class<Note> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                             MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws IOException {
            entityStream.readAllBytes();
            throw new IOException(new MalformedXmlException("Unexpected end of element"));
        }
    }

    /** A body the server cannot bind, whatever the client sends, read by {@link UnbindableReader}. */
    public record Sealed(String text) { }

    /** Fails as a binder that the module system keeps out of the target type. */
    @Provider
    @Consumes(MediaType.TEXT_PLAIN)
    public static final class UnbindableReader implements MessageBodyReader<Sealed> {
        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Sealed.class;
        }

        @Override
        public Sealed readFrom(Class<Sealed> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                               MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
                throws IOException {
            entityStream.readAllBytes();
            throw new IllegalStateException("cannot bind",
                    new IllegalAccessException("module io.vidocq.app does not open io.vidocq.app.dto"));
        }
    }

    @Path("orders")
    public static final class Orders {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        public String place(Order order) {
            return order.text();
        }

        @POST
        @Path("note")
        @Consumes(MediaType.APPLICATION_XML)
        public String note(Note note) {
            return note.text();
        }

        @POST
        @Path("sealed")
        @Consumes(MediaType.TEXT_PLAIN)
        public String sealed(Sealed sealed) {
            return sealed.text();
        }

        // Always throws on purpose: the runtime calls it reflectively, to test an exception escaping a resource.
        @GET
        @Path("boom")
        @SuppressWarnings("DoNotCallSuggester")
        public String boom() {
            throw new IllegalStateException("boom");
        }
    }

    private final List<LogRecord> errors = new CopyOnWriteArrayList<>();
    private final Handler errorHandler = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            if (logRecord.getLevel().intValue() >= Level.SEVERE.intValue()) errors.add(logRecord);
        }

        @Override
        public void flush() {
            // nothing is buffered
        }

        @Override
        public void close() {
            // nothing to release
        }
    };
    private final Logger root = Logger.getLogger("");
    private InMemorySpanExporter exporter;
    private SdkTracerProvider provider;
    private SeBootstrap.Instance server;

    @BeforeEach
    void start() throws Exception {
        exporter = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        Set<Object> singletons = Set.of(new HumboldtServerFiltersTest.TestableRequestFilter(provider),
                new HumboldtServerResponseFilter(), new HumboldtEntityReadInterceptor(), new HumboldtSpanFinalizer(),
                new JsonReader(), new XmlReader(), new UnbindableReader());
        Application application = new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Orders.class);
            }

            // The only way Jakarta REST hands SeBootstrap provider instances, which the request filter needs.
            @Override
            @SuppressWarnings({"deprecation", "java:S1874"})
            public Set<Object> getSingletons() {
                return singletons;
            }
        };
        server = SeBootstrap.start(application, SeBootstrap.Configuration.builder()
                .host("127.0.0.1").port(0).build()).toCompletableFuture().get(30, TimeUnit.SECONDS);
        root.addHandler(errorHandler);
    }

    @AfterEach
    void stop() throws Exception {
        root.removeHandler(errorHandler);
        server.stop().toCompletableFuture().get(30, TimeUnit.SECONDS);
        provider.close();
    }

    private URI uri(String path) {
        return server.configuration().baseUriBuilder().path(path).build();
    }

    private SpanData onlySpan() {
        List<SpanData> spans = exporter.getFinishedSpans();
        assertEquals(1, spans.size(), spans::toString);
        return spans.getFirst();
    }

    /** The status and body of an answer. */
    private record Reply(int status, String body) { }

    /** The answer to {@code method path}, with {@code json} as its body when not {@code null}. */
    private Reply call(String method, String path, String json) throws IOException {
        return call(method, path, MediaType.APPLICATION_JSON, json);
    }

    /** The answer to {@code method path}, with {@code body} of {@code type} when not {@code null}. */
    private Reply call(String method, String path, String type, String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri(path).toURL().openConnection();
        try {
            connection.setRequestMethod(method);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", type);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            InputStream answer = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            if (answer == null) return new Reply(status, "");
            try (answer) {
                return new Reply(status, new String(answer.readAllBytes(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void a_malformed_json_body_keeps_its_400_logs_no_error_and_annotates_the_span() throws Exception {
        Reply reply = call("POST", "orders", "not json");

        assertEquals(400, reply.status(), reply::body);
        assertEquals("", reply.body(), "the client is told nothing of the parser's message");
        assertTrue(errors.isEmpty(), () -> "error lines: " + errors.stream().map(LogRecord::getMessage).toList());
        SpanData span = onlySpan();
        assertEquals(400L, span.attributes().get(STATUS));
        assertEquals(StatusCode.UNSET, span.status().code(), "a 4xx is the client's error, not the server's");
        List<EventData> exceptions = span.events().stream().filter(e -> e.name().equals("exception")).toList();
        assertEquals(1, exceptions.size(), span.events()::toString);
        assertEquals(MalformedJsonException.class.getCanonicalName(),
                exceptions.getFirst().attributes().get(EXCEPTION_TYPE));
    }

    @Test
    void the_span_records_the_type_of_a_read_failure_and_nothing_a_request_body_could_have_put_in_it() throws Exception {
        Reply reply = call("POST", "orders", "not s3cr3t json");

        assertEquals(400, reply.status(), reply::body);
        SpanData span = onlySpan();
        List<EventData> exceptions = exceptionEvents(span);
        assertEquals(1, exceptions.size(), span.events()::toString);
        io.opentelemetry.api.common.Attributes recorded = exceptions.getFirst().attributes();
        org.junit.jupiter.api.Assertions.assertNotNull(recorded.get(EXCEPTION_TYPE), recorded::toString);
        org.junit.jupiter.api.Assertions.assertNull(recorded.get(AttributeKey.stringKey("exception.message")), recorded::toString);
        org.junit.jupiter.api.Assertions.assertNull(recorded.get(AttributeKey.stringKey("exception.stacktrace")), recorded::toString);
        assertTrue(!span.events().toString().contains("s3cr3t"), span.events()::toString);
    }

    @Test
    void a_malformed_body_a_reader_wraps_in_an_io_exception_keeps_its_400() throws Exception {
        // Cassini hands the mapper the cause of such an IOException, not the IOException itself.
        Reply reply = call("POST", "orders/note", MediaType.APPLICATION_XML, "<note>");

        assertEquals(400, reply.status(), reply::body);
        assertEquals("", reply.body());
        assertTrue(errors.isEmpty(), () -> "error lines: " + errors.stream().map(LogRecord::getMessage).toList());
        SpanData span = onlySpan();
        assertEquals(400L, span.attributes().get(STATUS));
        assertEquals(StatusCode.UNSET, span.status().code());
        assertEquals(1, exceptionEvents(span).size(), span.events()::toString);
    }

    @Test
    void a_type_the_server_cannot_bind_is_a_500_with_one_exception_event() throws Exception {
        Reply reply = call("POST", "orders/sealed", MediaType.TEXT_PLAIN, "anything");

        assertEquals(500, reply.status(), reply::body);
        assertEquals("", reply.body());
        assertEquals(1, errors.size(), () -> "one error line: " + errors.stream().map(LogRecord::getMessage).toList());
        SpanData span = onlySpan();
        assertEquals(500L, span.attributes().get(STATUS));
        assertEquals(StatusCode.ERROR, span.status().code());
        assertEquals(1, exceptionEvents(span).size(), () -> "recorded once, not by the interceptor and the mapper "
                + "both: " + span.events());
    }

    private static List<EventData> exceptionEvents(SpanData span) {
        return span.events().stream().filter(e -> e.name().equals("exception")).toList();
    }

    @Test
    void a_well_formed_body_records_no_exception() throws Exception {
        assertEquals(200, call("POST", "orders", "{}").status());
        SpanData span = onlySpan();
        assertEquals(200L, span.attributes().get(STATUS));
        assertTrue(span.events().isEmpty(), span.events()::toString);
    }

    @Test
    void a_resource_method_that_throws_records_the_exception_on_a_500_span_in_error() throws Exception {
        Reply reply = call("GET", "orders/boom", null);

        assertEquals(500, reply.status());
        assertEquals("", reply.body(), "the client learns nothing of the failure");
        assertEquals(1, errors.size(), () -> "one error line: " + errors.stream().map(LogRecord::getMessage).toList());
        SpanData span = onlySpan();
        assertEquals(500L, span.attributes().get(STATUS));
        assertEquals(StatusCode.ERROR, span.status().code());
        List<EventData> exceptions = span.events().stream().filter(e -> e.name().equals("exception")).toList();
        assertEquals(1, exceptions.size(), span.events()::toString);
        assertEquals(IllegalStateException.class.getName(), exceptions.getFirst().attributes().get(EXCEPTION_TYPE));
    }
}
