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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor;
import io.vidocq.jakartaee.foy.websocket.it.CompiledApplication;
import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerEndpoint;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.annotation.Annotation;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two readers of an annotated endpoint, {@code foy-processor} for its source and {@link EndpointClassReader} for
 * its class file, say the same of each endpoint of one corpus (WEBSOCKET.md section 9.4): a rule added to one alone
 * fails here.
 */
class EndpointReadersTest {

    @TempDir Path tmp;

    static List<EndpointCorpus.Valid> valid() {
        return EndpointCorpus.VALID;
    }

    static List<EndpointCorpus.Invalid> invalid() {
        return EndpointCorpus.INVALID;
    }

    @ParameterizedTest
    @MethodSource("valid")
    void aValidEndpointIsDescribedTheSame(EndpointCorpus.Valid endpoint) throws Exception {
        String fromSource = fromSource(endpoint.source());

        assertEquals(endpoint.methods(), rendered);
        assertEquals(fromSource, fromClassFile(endpoint.source()));
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void anInvalidEndpointIsRefusedTheSame(EndpointCorpus.Invalid endpoint) throws Exception {
        try (var application = new CompiledApplication(tmp.resolve("source"))) {
            List<String> errors = application.errors(sources(endpoint.source()));
            assertTrue(errors.stream().anyMatch(e -> e.contains(endpoint.message())), errors::toString);
        }

        String refusal = assertThrows(DeploymentException.class, () -> fromClassFile(endpoint.source())).getMessage();
        assertTrue(refusal.contains(endpoint.message()), refusal);
    }

    @Test
    void theAnnotationIsReadWhole() throws Exception {
        String source = """
                package a;
                import jakarta.websocket.server.*;
                @ServerEndpoint(value = "/e/{id}", subprotocols = {"one", "two"}, encoders = PointText.class,
                        decoders = {PointText.class, PointBinary.class}, configurator = E.Own.class)
                public class E {
                    public static class Own extends ServerEndpointConfig.Configurator {}
                }
                """;

        String read = fromClassFile(source);

        assertEquals(fromSource(source), read);
        assertTrue(read.contains("a.E$Own") && read.contains("[one, two]"), read);
        String withTheDefault = source.replace("E.Own.class)", "ServerEndpointConfig.Configurator.class)");
        assertTrue(fromClassFile(withTheDefault).contains("configurator=null"));
    }

    private static final String CLIENT = """
            package a;
            import jakarta.websocket.*;
            import jakarta.websocket.server.*;
            @ClientEndpoint(subprotocols = {"one", "two"}, encoders = PointText.class,
                    decoders = {PointText.class, PointBinary.class}, configurator = E.Own.class)
            public class E {
                public static class Own extends ClientEndpointConfig.Configurator {}
                @OnOpen public void open(Session s, EndpointConfig c) {}
                @OnMessage public Point message(Point p) { return p; }
            }
            """;

    /** A client endpoint has the methods of a server one, and no path (WEBSOCKET.md section 10.7). */
    @Test
    void aClientEndpointIsDescribedTheSame() throws Exception {
        String fromSource = fromSource(CLIENT);

        assertEquals(List.of("OPEN open(SESSION Session, CONFIG EndpointConfig) void",
                "MESSAGE message(MESSAGE Point) Point"),
                rendered);
        assertTrue(fromSource.contains("path=null") && fromSource.contains("a.E$Own")
                && fromSource.contains("[one, two]"), fromSource);
        assertEquals(fromSource, fromClassFile(CLIENT, ClientEndpoint.class));
        String withTheDefault = CLIENT.replace("E.Own.class)", "ClientEndpointConfig.Configurator.class)");
        assertTrue(fromSource(withTheDefault).contains("configurator=null"));
        assertTrue(fromClassFile(withTheDefault, ClientEndpoint.class).contains("configurator=null"));
    }

    @Test
    void aPathParameterOfAClientIsRefusedTheSame() throws Exception {
        String source = CLIENT.replace("EndpointConfig c)", "@PathParam(\"id\") String id)");
        String message = "a.E.open: a @ClientEndpoint has no path, so no @PathParam";

        try (var application = new CompiledApplication(tmp.resolve("source"))) {
            List<String> errors = application.errors(sources(source));
            assertTrue(errors.stream().anyMatch(e -> e.contains(message)), errors::toString);
        }
        String refusal = assertThrows(DeploymentException.class, () -> fromClassFile(source, ClientEndpoint.class))
                .getMessage();
        assertTrue(refusal.contains(message), refusal);
    }

    /** What the processor cannot check of a class it does not compile: the type variables a subclass leaves free. */
    @Test
    void aTypeVariableNothingBindsIsItsBound() throws Exception {
        String source = """
                package a;
                import jakarta.websocket.*;
                import jakarta.websocket.server.*;
                @ServerEndpoint(value = "/e", decoders = PointText.class)
                public class E<P extends Point> extends Parent<P> {
                    @OnError public <T extends Throwable> void error(T error) {}
                }
                """;

        assertEquals(fromSource(source), fromClassFile(source));
    }

    @Test
    void aClassWithoutTheAnnotationIsNoEndpoint() throws Exception {
        try (var application = new CompiledApplication(tmp).archiveWithoutProcessor(sources("""
                package a;
                public class E {}
                """))) {
            assertFalse(EndpointClassReader.isDeployable(application.type("a.E"), ServerEndpoint.class));
            assertFalse(EndpointClassReader.isDeployable(int.class, ServerEndpoint.class));
        }
    }

    /** The methods of the last endpoint {@link #fromSource} read, as the corpus writes them. */
    private List<String> rendered;

    private String fromSource(String source) throws Exception {
        try (var application = new CompiledApplication(tmp.resolve("source" + System.nanoTime()))
                .archive(sources(source))) {
            EndpointDescriptor endpoint = ((AnnotatedEndpoint) application.type("a.E$$FoyComponent").getConstructor()
                    .newInstance()).endpoint();
            rendered = endpoint.methods().stream().map(EndpointReadersTest::render).toList();
            return endpoint.toString();
        }
    }

    private String fromClassFile(String source) throws Exception {
        return fromClassFile(source, ServerEndpoint.class);
    }

    private String fromClassFile(String source, Class<? extends Annotation> annotation) throws Exception {
        try (var application = new CompiledApplication(tmp.resolve("class" + System.nanoTime()))
                .archiveWithoutProcessor(sources(source))) {
            Class<?> type = application.type("a.E");
            assertTrue(EndpointClassReader.isDeployable(type, annotation));
            return EndpointClassReader.read(type, annotation).descriptor().toString();
        }
    }

    private static Map<String, String> sources(String endpoint) {
        var sources = new HashMap<>(EndpointCorpus.TYPES);
        sources.put("a.E", endpoint);
        return sources;
    }

    /** {@code KIND name(ROLE type variable, ...) returned max n}, the types without their package. */
    private static String render(EndpointDescriptor.Method method) {
        return method.kind() + " " + method.name() + method.parameters().stream()
                .map(p -> p.role() + " " + simple(p.type()) + (p.name() == null ? "" : " " + p.name()))
                .collect(Collectors.joining(", ", "(", ") ")) + simple(method.returnType())
                + (method.maxMessageSize() < 0 ? "" : " max " + method.maxMessageSize());
    }

    private static String simple(Class<?> type) {
        String name = type.getTypeName();
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
