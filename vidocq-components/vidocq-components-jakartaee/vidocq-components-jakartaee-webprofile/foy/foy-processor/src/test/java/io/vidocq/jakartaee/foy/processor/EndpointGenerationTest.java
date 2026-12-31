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
package io.vidocq.jakartaee.foy.processor;

import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.WebComponent;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The companion of a {@code @ServerEndpoint} class. What it describes and what does not compile: the corpus of
 * {@code EndpointReadersTest} in {@code foy-websocket}, which reads the class files too.
 */
class EndpointGenerationTest {

    @TempDir Path out;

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

    /** An encoder and decoder of integers. */
    private static String coder(String name, String form, String message) {
        return """
                package a;
                import jakarta.websocket.*;
                public class %1$s implements Encoder.%2$s<Integer>, Decoder.%2$s<Integer> {
                    public %3$s encode(Integer i) { return null; }
                    public Integer decode(%3$s m) { return 1; }
                    public boolean willDecode(%3$s m) { return true; }
                    public void init(EndpointConfig c) {}
                    public void destroy() {}
                }
                """.formatted(name, form, message);
    }

    private CompileHarness.Result compile(String endpoint) throws Exception {
        return CompileHarness.compile(out, Map.of("a.E", endpoint, "a.PointText", coder("PointText", "Text", "String"),
                "a.PointBinary", coder("PointBinary", "Binary", "java.nio.ByteBuffer")));
    }
}
