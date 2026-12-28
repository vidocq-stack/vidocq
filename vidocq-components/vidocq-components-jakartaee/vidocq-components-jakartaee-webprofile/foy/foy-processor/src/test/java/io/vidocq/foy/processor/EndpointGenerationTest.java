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
package io.vidocq.foy.processor;

import io.vidocq.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.foy.spi.gen.EndpointDescriptor;
import io.vidocq.foy.spi.gen.WebComponent;
import io.vidocq.foy.spi.gen.WebComponentDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The companion of a {@code @ServerEndpoint} class, and the compile errors of an invalid one. */
class EndpointGenerationTest {

    @TempDir Path out;

    static List<EndpointCorpus.Valid> valid() {
        return EndpointCorpus.VALID;
    }

    static List<EndpointCorpus.Invalid> invalid() {
        return EndpointCorpus.INVALID;
    }

    @ParameterizedTest
    @MethodSource("valid")
    void aValidEndpointIsDescribed(EndpointCorpus.Valid endpoint) throws Exception {
        assertEquals(endpoint.methods(), compiled(endpoint.source()).endpoint().methods().stream()
                .map(EndpointGenerationTest::render).toList());
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void anInvalidEndpointDoesNotCompile(EndpointCorpus.Invalid endpoint) throws Exception {
        var result = compile(endpoint.source());

        assertFalse(result.success(), "compiled");
        assertTrue(result.messages().contains(endpoint.message()), result::messages);
    }

    @Test
    void theAnnotationIsKeptWhole() throws Exception {
        EndpointDescriptor descriptor = compiled("""
                package a;
                import jakarta.websocket.server.*;
                @ServerEndpoint(value = "/e/{id}", subprotocols = {"one", "two"}, encoders = PointText.class,
                        decoders = {PointText.class, PointBinary.class}, configurator = E.Own.class)
                public class E {
                    public static class Own extends ServerEndpointConfig.Configurator {}
                }
                """).endpoint();

        assertEquals("/e/{id}", descriptor.path());
        assertEquals(List.of("one", "two"), descriptor.subprotocols());
        assertEquals(List.of("a.PointText"), descriptor.encoders().stream().map(Class::getName).toList());
        assertEquals(List.of("a.PointText", "a.PointBinary"),
                descriptor.decoders().stream().map(Class::getName).toList());
        assertEquals("a.E$Own", descriptor.configurator().getName());
    }

    @Test
    void anEndpointWithoutAConfiguratorHasNone() throws Exception {
        assertNull(compiled("""
                package a;
                @jakarta.websocket.server.ServerEndpoint("/e") public class E {}
                """).endpoint().configurator());
    }

    @Test
    void aCallReachesTheMethodAndGivesWhatItReturns() throws Throwable {
        AnnotatedEndpoint companion = compiled("""
                package a;
                import jakarta.websocket.*;
                import jakarta.websocket.server.*;
                @ServerEndpoint("/e/{n}")
                public class E {
                    public String opened = "";
                    @OnOpen public void open(@PathParam("n") int n) { opened = "with " + n; }
                    @OnMessage public String text(String m, boolean last) { return opened + ", " + m + ", " + last; }
                    @OnClose public void close() throws Exception { throw new java.io.IOException("as it is"); }
                }
                """);
        Object target = ((WebComponent) companion).newInstance();

        assertNull(companion.call(0, target, new Object[] {3}));
        assertEquals("with 3, hello, true", companion.call(1, target, new Object[] {"hello", true}));
        assertEquals("as it is", assertThrows(java.io.IOException.class,
                () -> companion.call(2, target, new Object[0])).getMessage());
        assertThrows(IllegalArgumentException.class, () -> companion.call(3, target, new Object[0]));
    }

    /** The scan leaves it out: a compile error would refuse an application the specification lets run. */
    @Test
    void anEndpointThatIsNotPublicIsLeftOutWithAWarning() throws Exception {
        var result = compile("""
                package a;
                @jakarta.websocket.server.ServerEndpoint("/e") class E {}
                """);

        assertTrue(result.success(), result::messages);
        assertTrue(result.messages().contains("WARNING: foy: a.E is annotated with @ServerEndpoint but is not a "
                + "public concrete class: it is not deployed"), result::messages);
        assertFalse(Files.exists(out.resolve("generated/a/E$$FoyComponent.java")));
    }

    @Test
    void theOtherClassesTheContainerCreatesHaveAPlainCompanion() throws Exception {
        var sources = Map.of("a.Own", """
                package a;
                public class Own extends jakarta.websocket.server.ServerEndpointConfig.Configurator {}
                """, "a.Choice", """
                package a;
                import java.util.Set;
                import jakarta.websocket.Endpoint;
                import jakarta.websocket.server.*;
                public class Choice implements ServerApplicationConfig {
                    public Set<ServerEndpointConfig> getEndpointConfigs(Set<Class<? extends Endpoint>> c) {
                        return Set.of();
                    }
                    public Set<Class<?>> getAnnotatedEndpointClasses(Set<Class<?>> c) { return c; }
                }
                """);
        var result = CompileHarness.compile(out, sources);
        assertTrue(result.success(), result::messages);

        for (String name : sources.keySet()) {
            var companion = (WebComponent) result.loader().loadClass(name + "$$FoyComponent").getConstructor()
                    .newInstance();
            assertEquals(WebComponentDescriptor.Kind.PLAIN, companion.descriptor().kind());
            assertEquals(name, companion.newInstance().getClass().getName());
            assertFalse(companion instanceof AnnotatedEndpoint);
        }
    }

    private AnnotatedEndpoint compiled(String source) throws Exception {
        var result = compile(source);
        assertTrue(result.success(), result::messages);
        return assertInstanceOf(AnnotatedEndpoint.class,
                result.loader().loadClass("a.E$$FoyComponent").getConstructor().newInstance());
    }

    private CompileHarness.Result compile(String endpoint) throws Exception {
        var sources = new HashMap<>(EndpointCorpus.TYPES);
        sources.put("a.E", endpoint);
        return CompileHarness.compile(out, sources);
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
