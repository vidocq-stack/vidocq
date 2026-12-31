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
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@link JsonbDeserializer} answers for one value: what it leaves unread of it, all of it included, is skipped, and
 * the document is read on from the next member or element.
 */
@DisplayName("JSON-B — a deserializer that does not read its whole value (BUG-20261204-92)")
class UnreadValueDeserializerTest {

    public record Secret(String value) {}

    private static final Secret HIDDEN = new Secret("hidden");

    /** Never reads the parser. */
    public static final class Unread implements JsonbDeserializer<Secret> {
        @Override
        public Secret deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            return HIDDEN;
        }
    }

    /** Reads its value up to the first key or scalar, and stops there. */
    public static final class FirstName implements JsonbDeserializer<Secret> {
        @Override
        public Secret deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            JsonParser.Event event = parser.next();
            while (event == JsonParser.Event.START_OBJECT || event == JsonParser.Event.START_ARRAY) event = parser.next();
            return new Secret(parser.getString());
        }
    }

    /** The loop of the {@link JsonbDeserializer} Javadoc: it reads while the parser has something to give. */
    public static final class WhileHasNext implements JsonbDeserializer<Secret> {
        @Override
        public Secret deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            StringBuilder strings = new StringBuilder();
            while (parser.hasNext()) {
                if (parser.next() == JsonParser.Event.VALUE_STRING) strings.append(parser.getString());
            }
            return new Secret(strings.toString());
        }
    }

    /** Reads {@code {"value": "v", "inner": <Secret>}} through the context, which calls this deserializer again. */
    public static final class Recursive implements JsonbDeserializer<Secret> {
        @Override
        public Secret deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            StringBuilder value = new StringBuilder();
            parser.next();
            JsonParser.Event event = parser.next();
            while (event == JsonParser.Event.KEY_NAME) {
                if ("inner".equals(parser.getString())) {
                    value.append(ctx.deserialize(Secret.class, parser).value());
                } else {
                    parser.next();
                    value.append(parser.getString());
                }
                event = parser.next();
            }
            return new Secret(value.append(event == JsonParser.Event.END_OBJECT ? ";" : "!").toString());
        }
    }

    public static class Holder {
        public String before;
        public Secret secret;
        public String after;
    }

    public record HolderRecord(Secret secret, String after) {}

    public static class CreatorHolder {
        final Secret secret;
        final String after;

        @JsonbCreator
        public CreatorHolder(@JsonbProperty("secret") @JsonbTypeDeserializer(Unread.class) Secret secret,
                             @JsonbProperty("after") String after) {
            this.secret = secret;
            this.after = after;
        }
    }

    public static class AnnotatedHolder {
        @JsonbTypeDeserializer(Unread.class)
        public Secret secret;
        public String after;
        public String inside;
    }

    private static Jsonb with(JsonbDeserializer<Secret> deserializer) {
        return JsonbBuilder.create(new JsonbConfig().withDeserializers(deserializer));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"s\"", "7", "true", "null", "{\"after\":\"in\",\"b\":[1,{}]}", "[\"after\",[{}]]", "{}", "[]"})
    void aDeserializerThatNeverReadsTheParser(String value) throws Exception {
        String json = "{\"before\":\"b\",\"secret\":" + value + ",\"after\":\"a\"}";
        try (Jsonb jsonb = with(new Unread())) {
            Holder holder = jsonb.fromJson(json, Holder.class);
            assertEquals("b", holder.before);
            assertEquals(HIDDEN, holder.secret);
            assertEquals("a", holder.after);

            assertEquals(new HolderRecord(HIDDEN, "a"), jsonb.fromJson(json, HolderRecord.class));
            assertEquals(List.of(HIDDEN, HIDDEN), jsonb.fromJson("[" + value + "," + value + "]",
                    TypeTokens.parameterized(List.class, Secret.class)));
            assertEquals(Map.of("x", HIDDEN, "y", HIDDEN), jsonb.fromJson("{\"x\":" + value + ",\"y\":" + value + "}",
                    TypeTokens.parameterized(Map.class, String.class, Secret.class)));
            assertEquals(HIDDEN, jsonb.fromJson(value, Secret.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"s\"", "null", "{\"inside\":\"in\",\"b\":[1,{}]}", "[\"after\",[{}]]"})
    void anAnnotatedPropertyOrCreatorParameterThatIsNotRead(String value) throws Exception {
        String json = "{\"secret\":" + value + ",\"after\":\"a\"}";
        try (Jsonb jsonb = JsonbBuilder.create()) {
            AnnotatedHolder holder = jsonb.fromJson(json, AnnotatedHolder.class);
            assertEquals(HIDDEN, holder.secret);
            assertEquals("a", holder.after);
            assertNull(holder.inside);

            CreatorHolder created = jsonb.fromJson(json, CreatorHolder.class);
            assertEquals(HIDDEN, created.secret);
            assertEquals("a", created.after);
        }
    }

    @Test
    void aDeserializerThatStopsInsideItsValue() throws Exception {
        try (Jsonb jsonb = with(new FirstName())) {
            Holder holder = jsonb.fromJson("{\"secret\":{\"k\":[1,{\"z\":{}}],\"after\":\"in\"},\"after\":\"a\"}", Holder.class);
            assertEquals("k", holder.secret.value());
            assertEquals("a", holder.after);
            assertEquals(List.of(new Secret("p"), new Secret("q")), jsonb.fromJson("[[[\"p\"],1],{\"q\":{}}]",
                    TypeTokens.parameterized(List.class, Secret.class)));
        }
    }

    @Test
    void aDeserializerThatReadsWhileThereIsSomethingReadsItsValueOnly() throws Exception {
        try (Jsonb jsonb = with(new WhileHasNext())) {
            Holder holder = jsonb.fromJson("{\"secret\":{\"k\":[\"x\",{\"z\":\"y\"}]},\"after\":\"a\"}", Holder.class);
            assertEquals("xy", holder.secret.value());
            assertEquals("a", holder.after);
            assertEquals(List.of(new Secret("p"), new Secret("q")), jsonb.fromJson("[\"p\",[\"q\"]]",
                    TypeTokens.parameterized(List.class, Secret.class)));
        }
    }

    @Test
    void aDeserializerCalledAgainForAMemberOfItsOwnValue() throws Exception {
        try (Jsonb jsonb = with(new Recursive())) {
            Holder holder = jsonb.fromJson("{\"secret\":{\"value\":\"a\",\"inner\":{\"value\":\"b\",\"inner\":"
                    + "{\"value\":\"c\"}},\"last\":\"d\"},\"after\":\"z\"}", Holder.class);
            assertEquals("abc;;d;", holder.secret.value());
            assertEquals("z", holder.after);
        }
    }

    /** Every call that reads a value also works before the first {@code next()}, on the value and not on what precedes. */
    @ParameterizedTest
    @MethodSource("callsWithoutNext")
    void aCallWithoutNextReadsTheValue(String value, String expected, Function<JsonParser, Object> call) throws Exception {
        try (Jsonb jsonb = with(calling(call))) {
            Holder holder = jsonb.fromJson("{\"secret\":" + value + ",\"after\":\"a\"}", Holder.class);
            assertEquals(expected, holder.secret.value());
            assertEquals("a", holder.after);

            List<Secret> elements = jsonb.fromJson("[" + value + "," + value + "]",
                    TypeTokens.parameterized(List.class, Secret.class));
            assertEquals(List.of(new Secret(expected), new Secret(expected)), elements);
        }
    }

    static Stream<Arguments> callsWithoutNext() {
        return Stream.of(
                call("\"s\"", "s", JsonParser::getString),
                call("12", "12", JsonParser::getInt),
                call("12", "12", JsonParser::getLong),
                call("1.5", "1.5", JsonParser::getBigDecimal),
                call("1.5", "false", JsonParser::isIntegralNumber),
                call("true", "true", JsonParser::getValue),
                call("{\"k\":[1]}", "{\"k\":[1]}", JsonParser::getValue),
                call("{\"k\":{}}", "{\"k\":{}}", JsonParser::getObject),
                call("[1,[2]]", "[1,[2]]", JsonParser::getArray),
                call("[1,[2],{}]", "3", p -> p.getArrayStream().count()),
                call("{\"k\":1,\"l\":[]}", "2", p -> p.getObjectStream().count()),
                call("{\"k\":{}}", "END_OBJECT", p -> { p.skipObject(); return p.currentEvent(); }),
                call("[[1],2]", "END_ARRAY", p -> { p.skipArray(); return p.currentEvent(); }),
                call("\"s\"", "VALUE_STRING", p -> { p.skipObject(); return p.currentEvent(); }),
                call("\"s\"", "null", JsonParser::currentEvent),
                call("\"s\"", "true", p -> p.getLocation() != null),
                call("[1]", "closed", p -> { p.close(); return "closed"; }));
    }

    private static Arguments call(String value, String expected, Function<JsonParser, Object> call) {
        return Arguments.of(value, expected, call);
    }

    private static JsonbDeserializer<Secret> calling(Function<JsonParser, Object> call) {
        return new Calling(call);
    }

    private record Calling(Function<JsonParser, Object> call) implements JsonbDeserializer<Secret> {
        @Override
        public Secret deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            return new Secret(String.valueOf(call.apply(parser)));
        }
    }

    @Test
    void aSkipFromTheEndOfAnInnerStructureEndsTheOuterOne() throws Exception {
        Function<JsonParser, Object> skip = p -> {
            while (p.next() != JsonParser.Event.END_OBJECT) p.hasNext();
            p.skipObject();
            return p.hasNext();
        };
        try (Jsonb jsonb = with(calling(skip))) {
            Holder holder = jsonb.fromJson("{\"secret\":{\"in\":{},\"after\":\"in\"},\"after\":\"a\"}", Holder.class);
            assertEquals("false", holder.secret.value());
            assertEquals("a", holder.after);
        }
    }

    @Test
    void nothingIsReadPastTheValue() throws Exception {
        Function<JsonParser, Object> tooFar = p -> { p.next(); return p.next(); };
        try (Jsonb jsonb = with(calling(tooFar))) {
            var e = assertThrows(JsonbException.class,
                    () -> jsonb.fromJson("{\"secret\":\"s\",\"after\":\"a\"}", Holder.class));
            assertInstanceOf(NoSuchElementException.class, e.getCause());
        }
    }

    @Test
    void theValueOfAWholeDocumentAsAStream() throws Exception {
        try (Jsonb jsonb = with(calling(p -> p.getValueStream().toList()))) {
            assertEquals(new Secret("[{\"k\":[1]}]"), jsonb.fromJson("{\"k\":[1]}", Secret.class));
        }
    }

    /** Gives its value to the deserializer of another type without reading it. */
    public static final class Delegating implements JsonbDeserializer<Holder> {
        @Override
        public Holder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            var holder = new Holder();
            holder.secret = ctx.deserialize(Secret.class, parser);
            holder.after = String.valueOf(parser.hasNext());
            return holder;
        }
    }

    @Test
    void aDeserializerThatGivesItsWholeValueToAnother() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(new Delegating(), new FirstName()))) {
            List<Holder> holders = jsonb.fromJson("[{\"k\":[1]},[[\"l\"],2],\"m\"]",
                    TypeTokens.parameterized(List.class, Holder.class));
            assertEquals(List.of("k", "l", "m"), holders.stream().map(h -> h.secret.value()).toList());
            assertEquals(List.of("false", "false", "false"), holders.stream().map(h -> h.after).toList());

            Map<String, Holder> byName = jsonb.fromJson("{\"x\":{\"k\":[1]},\"y\":\"m\"}",
                    TypeTokens.parameterized(Map.class, String.class, Holder.class));
            assertEquals("k", byName.get("x").secret.value());
            assertEquals("m", byName.get("y").secret.value());
        }
    }

    @Test
    void theParsersOfNestedDeserializersDoNotPileUp() throws Exception {
        try (Jsonb jsonb = with(new Recursive())) {
            assertEquals(wrappers(jsonb, 2), wrappers(jsonb, 400));
        }
    }

    private static int wrappers(Jsonb jsonb, int depth) {
        var source = new WrapperCountingReader("{\"value\":\"v\",\"inner\":".repeat(depth) + "{\"value\":\"leaf\"}"
                + "}".repeat(depth));
        jsonb.fromJson(source, Secret.class);
        return source.mostWrappers();
    }
}
