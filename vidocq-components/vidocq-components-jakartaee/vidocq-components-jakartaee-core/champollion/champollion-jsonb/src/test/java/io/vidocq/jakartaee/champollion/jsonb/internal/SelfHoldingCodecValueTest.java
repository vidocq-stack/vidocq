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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerationException;
import jakarta.json.stream.JsonGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-165: a codec that hands back the value it writes inside another value, a serializer the configuration
 * registers that hands back the value itself, or an adapter that returns a value holding the instance it adapts, met
 * the same instance again and again until the stack overflowed: the write ended in the {@code JsonbException} of
 * BUG-20261206-109, "nested too deeply", after a {@code StackOverflowError}. A codec that meets again, in the same
 * write, the instance it is writing, again and again, now stops after a few times with a {@code JsonbException} that
 * names it; one that meets it once and writes a reference to it, breaking a cycle itself, is written as before.
 */
@DisplayName("JSON-B — a codec that hands back a value holding the instance it writes (BUG-20261210-165)")
class SelfHoldingCodecValueTest {

    public static class Pet {
        public String name = "rex";
    }

    /** Hands the pet back inside a list. */
    public static class ListingSerializer implements JsonbSerializer<Pet> {
        @Override
        public void serialize(Pet pet, JsonGenerator g, SerializationContext ctx) {
            ctx.serialize(List.of(pet), g);
        }
    }

    /** Hands the pet itself back. */
    public static class HandBackSerializer implements JsonbSerializer<Pet> {
        @Override
        public void serialize(Pet pet, JsonGenerator g, SerializationContext ctx) {
            ctx.serialize(pet, g);
        }
    }

    /** Returns a map holding the pet. */
    public static class WrappingAdapter implements JsonbAdapter<Pet, Map<String, Object>> {
        @Override
        public Map<String, Object> adaptToJson(Pet pet) {
            return Map.of("w", pet);
        }

        @Override
        public Pet adaptFromJson(Map<String, Object> map) {
            return new Pet();
        }
    }

    /** Returns a map holding the value it adapts, which carries this adapter on its class. */
    public static class AdaptedWrappingAdapter implements JsonbAdapter<SelfAdapted, Map<String, Object>> {
        @Override
        public Map<String, Object> adaptToJson(SelfAdapted value) {
            return Map.of("w", value);
        }

        @Override
        public SelfAdapted adaptFromJson(Map<String, Object> map) {
            return new SelfAdapted();
        }
    }

    @JsonbTypeAdapter(AdaptedWrappingAdapter.class)
    public static class SelfAdapted {
        public String name = "rex";
    }

    /** Hands its value back inside a list. */
    public static class TypeListingSerializer implements JsonbSerializer<Listed> {
        @Override
        public void serialize(Listed value, JsonGenerator g, SerializationContext ctx) {
            ctx.serialize(List.of(value), g);
        }
    }

    @JsonbTypeSerializer(TypeListingSerializer.class)
    public static class Listed {
        public String name = "rex";
    }

    /** A box written by a serializer that wraps it: a chain of boxes is no cycle, however long. */
    public static class BoxSerializer implements JsonbSerializer<Box> {
        @Override
        public void serialize(Box box, JsonGenerator g, SerializationContext ctx) {
            g.writeStartObject();
            ctx.serialize("inner", box.inner, g);
            ctx.serialize("again", box.inner, g);
            g.writeEnd();
        }
    }

    public static class Box {
        public Box inner;
    }

    /** Hands the pet back {@code tries} times, swallowing each refusal, and counts its runs. */
    public static class SwallowingSerializer implements JsonbSerializer<Pet> {
        private final int tries;
        private int runs;

        SwallowingSerializer(int tries) {
            this.tries = tries;
        }

        @Override
        public void serialize(Pet pet, JsonGenerator g, SerializationContext ctx) {
            runs++;
            for (int i = 0; i < tries; i++) {
                try {
                    ctx.serialize(pet, g);
                } catch (JsonbException _) {
                    // The refusal, swallowed on purpose: the codec tries again.
                }
            }
        }
    }

    /** The graph a -> b -> a, written once each, then as a reference. */
    private static final String CYCLE_BROKEN = "{\"name\":\"a\",\"next\":[{\"name\":\"b\",\"next\":[{\"$ref\":\"a\"}]}]}";

    /** A node of a graph, written by a serializer on its class that breaks the cycles itself. */
    @JsonbTypeSerializer(TypeRefSerializer.class)
    public static class TypeNode {
        public final String name;
        public final List<TypeNode> next = new ArrayList<>();

        TypeNode(String name) {
            this.name = name;
        }
    }

    /** Writes a node the first time, a reference to it after: the nodes seen are the test's, shared by every instance. */
    public static class TypeRefSerializer implements JsonbSerializer<TypeNode> {
        static final Set<TypeNode> SEEN = Collections.newSetFromMap(new IdentityHashMap<>());

        @Override
        public void serialize(TypeNode node, JsonGenerator g, SerializationContext ctx) {
            if (!SEEN.add(node)) {
                g.writeStartObject().write("$ref", node.name).writeEnd();
                return;
            }
            g.writeStartObject().write("name", node.name).writeKey("next").writeStartArray();
            node.next.forEach(child -> ctx.serialize(child, g));
            g.writeEnd().writeEnd();
        }
    }

    /** A node of a graph, written by a serializer or an adapter of the configuration. */
    public static class Node {
        public final String name;
        public final List<Node> next = new ArrayList<>();

        Node(String name) {
            this.name = name;
        }
    }

    /** Writes a node the first time, a reference to it after. */
    public static class RefSerializer implements JsonbSerializer<Node> {
        private final Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        @Override
        public void serialize(Node node, JsonGenerator g, SerializationContext ctx) {
            if (!seen.add(node)) {
                g.writeStartObject().write("$ref", node.name).writeEnd();
                return;
            }
            g.writeStartObject().write("name", node.name).writeKey("next").writeStartArray();
            node.next.forEach(child -> ctx.serialize(child, g));
            g.writeEnd().writeEnd();
        }
    }

    /** Adapts a node to its members the first time, to a reference to it after. */
    public static class RefAdapter implements JsonbAdapter<Node, Map<String, Object>> {
        private final Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        @Override
        public Map<String, Object> adaptToJson(Node node) {
            Map<String, Object> map = new LinkedHashMap<>();
            if (!seen.add(node)) {
                map.put("$ref", node.name);
                return map;
            }
            map.put("name", node.name);
            map.put("next", node.next);
            return map;
        }

        @Override
        public Node adaptFromJson(Map<String, Object> map) {
            return new Node(String.valueOf(map.get("name")));
        }
    }

    /** The graph a -> b -> a. */
    private static <N> N cycle(Function<String, N> node, Function<N, List<N>> next) {
        N a = node.apply("a");
        N b = node.apply("b");
        next.apply(a).add(b);
        next.apply(b).add(a);
        return a;
    }

    /** The write fails at once with a message naming the codec and the class, and no overflow behind it. */
    private static void refusedAsSelfHolding(Executable write, String codec, String type) {
        JsonbException e = assertThrows(JsonbException.class, write);
        String message = e.getMessage();
        assertTrue(message.contains(codec) && message.contains(type) && message.contains("holds the instance"),
                message);
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertTrue(!(t instanceof StackOverflowError), "a stack overflow behind " + message);
        }
    }

    @Test
    void aConfiguredSerializerThatHandsBackAValueHoldingItsInstanceIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new ListingSerializer()))) {
            refusedAsSelfHolding(() -> jsonb.toJson(new Pet()), "ListingSerializer", "Pet");
            refusedAsSelfHolding(() -> jsonb.toJson(List.of(new Pet())), "ListingSerializer", "Pet");
        }
    }

    @Test
    void aConfiguredSerializerThatHandsBackItsInstanceIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new HandBackSerializer()))) {
            refusedAsSelfHolding(() -> jsonb.toJson(new Pet()), "HandBackSerializer", "Pet");
        }
    }

    @Test
    void aConfiguredAdapterReturningAValueHoldingItsInstanceIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new WrappingAdapter()))) {
            refusedAsSelfHolding(() -> jsonb.toJson(new Pet()), "WrappingAdapter", "Pet");
        }
    }

    @Test
    void aTypeAdapterReturningAValueHoldingItsInstanceIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            refusedAsSelfHolding(() -> jsonb.toJson(new SelfAdapted()), "AdaptedWrappingAdapter", "SelfAdapted");
        }
    }

    @Test
    void aTypeSerializerHandingBackAValueHoldingItsInstanceIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            refusedAsSelfHolding(() -> jsonb.toJson(new Listed()), "TypeListingSerializer", "Listed");
        }
    }

    /** The same instance written twice, one after the other, or two instances along a chain, is no cycle. */
    @Test
    void anInstanceWrittenTwiceOrAChainOfInstancesIsWritten() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new BoxSerializer()))) {
            Box root = new Box();
            Box current = root;
            // Each box writes its inner one twice: ten levels, 2,047 writes.
            for (int i = 0; i < 10; i++) {
                current.inner = new Box();
                current = current.inner;
            }
            String json = jsonb.toJson(root);
            assertTrue(json.startsWith("{\"inner\":{\"inner\":"), json);
            Pet pet = new Pet();
            assertEquals("[{\"name\":\"rex\"},{\"name\":\"rex\"}]", jsonb.toJson(List.of(pet, pet)));
        }
    }

    /**
     * A codec that catches the refusal and hands the instance back again is refused at once for the rest of the write:
     * 16 tries at each of the 8 levels ran it about 16^8 times over, where it runs 8 times. Having swallowed every
     * refusal, it wrote nothing: the write fails on the empty document, the generator's failure carrying the refusal
     * it swallowed, which names the codec (BUG-20261211-32).
     */
    @Test
    void aCodecThatSwallowsTheRefusalIsRefusedAtOnceAfterIt() throws Exception {
        SwallowingSerializer serializer = new SwallowingSerializer(16);
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(serializer))) {
            Pet pet = new Pet();
            JsonGenerationException e = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(JsonGenerationException.class, () -> jsonb.toJson(pet)));
            refusalCarried(e, "SwallowingSerializer", "Pet");
            assertEquals(CodecCalls.MAX_REENTRIES, serializer.runs);
            var stream = new java.io.ByteArrayOutputStream();
            refusalCarried(assertThrows(JsonGenerationException.class, () -> jsonb.toJson(pet, stream)),
                    "SwallowingSerializer", "Pet");
        }
    }

    /** {@code failure} carries, as a suppressed exception, the refusal of {@code codec} writing {@code type}. */
    private static void refusalCarried(JsonGenerationException failure, String codec, String type) {
        Throwable[] suppressed = failure.getSuppressed();
        assertEquals(1, suppressed.length, failure::toString);
        refusedAsSelfHolding(() -> { throw suppressed[0]; }, codec, type);
    }

    /**
     * A codec that recovered from its refusal, then a serializer that breaks the generator: the generator's failure,
     * of its own type and message, not one that blames the codec that recovered (BUG-20261211-32).
     */
    @Test
    void aGeneratorFailureAfterARecoveredRefusalIsTheGenerators() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withSerializers(new RecoveringSerializer(), new BreakingSerializer()))) {
            Broken broken = new Broken();
            String alone = assertThrows(JsonGenerationException.class, () -> jsonb.toJson(broken)).getMessage();
            PetAndBroken pair = new PetAndBroken();
            JsonGenerationException e = assertThrows(JsonGenerationException.class, () -> jsonb.toJson(pair));
            assertEquals(alone, e.getMessage());
            var stream = new java.io.ByteArrayOutputStream();
            assertEquals(alone, assertThrows(JsonGenerationException.class, () -> jsonb.toJson(pair, stream))
                    .getMessage());
        }
    }

    public static class Broken {
        public int x = 1;
    }

    public static class PetAndBroken {
        public Pet a = new Pet();
        public Broken b = new Broken();
    }

    /** Writes a key and its value where a value is expected: the generator refuses it. */
    public static class BreakingSerializer implements JsonbSerializer<Broken> {
        @Override
        public void serialize(Broken broken, JsonGenerator g, SerializationContext ctx) {
            g.writeStartArray();
            g.write("k", "v");
            g.writeEnd();
        }
    }

    /** A serializer that writes nothing, with no refusal behind: the generator's own failure, as it is. */
    @Test
    void aSerializerThatWritesNothingFailsOnTheGenerator() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new SilentSerializer()))) {
            Pet pet = new Pet();
            assertThrows(JsonGenerationException.class, () -> jsonb.toJson(pet));
        }
    }

    /** A codec that catches the refusal and writes something else in its place: what it wrote. */
    @Test
    void aCodecThatRecoversFromTheRefusalIsWritten() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new RecoveringSerializer()))) {
            assertEquals("\"cycle\"", jsonb.toJson(new Pet()));
        }
    }

    /** Writes nothing. */
    public static class SilentSerializer implements JsonbSerializer<Pet> {
        @Override
        public void serialize(Pet pet, JsonGenerator g, SerializationContext ctx) {
            // Nothing written, on purpose: the document stays empty.
        }
    }

    /** Hands the pet back, and writes a string in its place when that is refused. */
    public static class RecoveringSerializer implements JsonbSerializer<Pet> {
        @Override
        public void serialize(Pet pet, JsonGenerator g, SerializationContext ctx) {
            try {
                ctx.serialize(pet, g);
            } catch (JsonbException _) {
                g.write("cycle");
            }
        }
    }

    /** A serializer on the class that meets a node again and writes a reference to it breaks the cycle itself. */
    @Test
    void aTypeSerializerThatBreaksACycleItselfIsWritten() throws Exception {
        TypeNode a = cycle(TypeNode::new, node -> node.next);
        TypeRefSerializer.SEEN.clear();
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals(CYCLE_BROKEN, jsonb.toJson(a));
        } finally {
            TypeRefSerializer.SEEN.clear();
        }
    }

    /** The same, by a serializer of the configuration. */
    @Test
    void aConfiguredSerializerThatBreaksACycleItselfIsWritten() throws Exception {
        Node a = cycle(Node::new, node -> node.next);
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new RefSerializer()))) {
            assertEquals(CYCLE_BROKEN, jsonb.toJson(a));
        }
    }

    /** The same, by an adapter of the configuration. */
    @Test
    void aConfiguredAdapterThatBreaksACycleItselfIsWritten() throws Exception {
        Node a = cycle(Node::new, node -> node.next);
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new RefAdapter()))) {
            assertEquals(CYCLE_BROKEN, jsonb.toJson(a));
        }
    }
}
