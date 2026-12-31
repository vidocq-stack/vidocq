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
package io.vidocq.jakartaee.champollion.codegen.apt;

import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A property serializer or adapter that hands back a value holding the instance it writes, on a type with a generated
 * binding: the binding guards the codec as the runtime does, and the write is refused after a few nested calls,
 * naming the codec, instead of overflowing the stack (BUG-20261211-31).
 */
class SelfHoldingCodecBindingsTest {

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("loop.Resource", """
                    package loop;
                    import jakarta.ws.rs.*;
                    @Path("/loop")
                    public class Resource {
                        @GET @Path("listed") public Listed listed() { return null; }
                        @GET @Path("wrapped") public Wrapped wrapped() { return null; }
                        @GET @Path("chain") public Chain chain() { return null; }
                    }
                    """),
            Map.entry("loop.Listed", """
                    package loop;
                    public class Listed {
                        public String name = "rex";
                        @jakarta.json.bind.annotation.JsonbTypeSerializer(Lister.class)
                        public Listed getSelf() { return this; }
                    }
                    """),
            Map.entry("loop.Lister", """
                    package loop;
                    public class Lister implements jakarta.json.bind.serializer.JsonbSerializer<Listed> {
                        public void serialize(Listed value, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            ctx.serialize(java.util.List.of(value), g);
                        }
                    }
                    """),
            Map.entry("loop.Wrapped", """
                    package loop;
                    public class Wrapped {
                        public String name = "rex";
                        @jakarta.json.bind.annotation.JsonbTypeAdapter(Wrapper.class)
                        public Wrapped getSelf() { return this; }
                    }
                    """),
            Map.entry("loop.Wrapper", """
                    package loop;
                    public class Wrapper implements jakarta.json.bind.adapter.JsonbAdapter<Wrapped,
                            java.util.Map<String, Object>> {
                        public java.util.Map<String, Object> adaptToJson(Wrapped value) {
                            return java.util.Map.of("w", value);
                        }
                        public Wrapped adaptFromJson(java.util.Map<String, Object> map) { return new Wrapped(); }
                    }
                    """),
            Map.entry("loop.Chain", """
                    package loop;
                    public class Chain {
                        private final Chain inner;
                        public Chain() { this(null); }
                        public Chain(Chain inner) { this.inner = inner; }
                        @jakarta.json.bind.annotation.JsonbTypeSerializer(Boxer.class)
                        public Chain getInner() { return inner; }
                    }
                    """),
            Map.entry("loop.Boxer", """
                    package loop;
                    public class Boxer implements jakarta.json.bind.serializer.JsonbSerializer<Chain> {
                        public void serialize(Chain value, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            ctx.serialize(java.util.List.of(value), g);
                        }
                    }
                    """));

    /** The write fails with a message naming the codec and the class, and no overflow behind it. */
    private static void refusedAsSelfHolding(JsonbException e, String codec, String type) {
        String message = e.getMessage();
        assertTrue(message.contains(codec) && message.contains(type) && message.contains("holds the instance"),
                message);
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertFalse(t instanceof StackOverflowError, "a stack overflow behind " + message);
        }
    }

    @Test
    void a_property_serializer_that_hands_back_its_instance_is_refused_by_the_binding(@TempDir Path tmp)
            throws Exception {
        try (GeneratedBindings b = GeneratedBindings.compile(tmp, SOURCES)) {
            assertTrue(b.hasBinding("loop.Listed"), b.notes()::toString);
            Object listed = b.newInstance("loop.Listed");
            try (var jsonb = b.jsonbWithBindings()) {
                refusedAsSelfHolding(assertThrows(JsonbException.class, () -> jsonb.toJson(listed)),
                        "loop.Lister", "loop.Listed");
            }
            var runtime = b.runtime();
            refusedAsSelfHolding(assertThrows(JsonbException.class, () -> runtime.toJson(listed)),
                    "loop.Lister", "loop.Listed");
        }
    }

    @Test
    void a_property_adapter_that_returns_a_value_holding_its_instance_is_refused_by_the_binding(@TempDir Path tmp)
            throws Exception {
        try (GeneratedBindings b = GeneratedBindings.compile(tmp, SOURCES)) {
            assertTrue(b.hasBinding("loop.Wrapped"), b.notes()::toString);
            Object wrapped = b.newInstance("loop.Wrapped");
            try (var jsonb = b.jsonbWithBindings()) {
                refusedAsSelfHolding(assertThrows(JsonbException.class, () -> jsonb.toJson(wrapped)),
                        "loop.Wrapper", "loop.Wrapped");
            }
        }
    }

    /** A chain of instances written by the same codec is no cycle: it is written however long, as by the runtime. */
    @Test
    void a_chain_written_by_a_property_serializer_is_written(@TempDir Path tmp) throws Exception {
        try (GeneratedBindings b = GeneratedBindings.compile(tmp, SOURCES)) {
            Object chain = b.newInstance("loop.Chain");
            for (int i = 0; i < 40; i++) chain = b.newInstance("loop.Chain", chain);
            try (var jsonb = b.jsonbWithBindings()) {
                assertEquals(b.runtime().toJson(chain), jsonb.toJson(chain));
            }
        }
    }
}
