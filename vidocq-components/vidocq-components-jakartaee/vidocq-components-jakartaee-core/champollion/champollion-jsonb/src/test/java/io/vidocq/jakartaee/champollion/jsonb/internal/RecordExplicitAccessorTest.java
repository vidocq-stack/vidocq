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
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbNillable;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A JSON-B annotation on a record component lands on the private field and on the accessor the compiler writes
 * (JLS 8.10.3); a record that declares its accessor itself keeps it on the field only. The component's
 * customisation holds in both cases (BUG-20261212-34).
 */
@DisplayName("JSON-B — annotations of a record component whose accessor the record declares")
class RecordExplicitAccessorTest {

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    public record Account(String login, @JsonbTransient String hash) {
        @Override public String hash() { return hash; }
    }

    public record Named(@JsonbProperty("full_name") String name) {
        @Override public String name() { return name; }
    }

    public record Upper(@JsonbTypeAdapter(UpperAdapter.class) String code) {
        @Override public String code() { return code; }
    }

    public record Noted(String title, @JsonbNillable String note) {
        @Override public String note() { return note; }
    }

    public record Priced(@JsonbNumberFormat(value = "#0.00", locale = "en") double price) {
        @Override public double price() { return price; }
    }

    /** The accessor and the component name the property differently: the accessor wins, as on a bean's getter. */
    public record Conflict(@JsonbProperty("b") String v) {
        @JsonbProperty("a") @Override public String v() { return v; }
    }

    public record Compact(String login, @JsonbTransient String hash) {
        public Compact {
            java.util.Objects.requireNonNull(login);
        }
    }

    public record CompactOwnAccessor(String login, @JsonbTransient String hash) {
        public CompactOwnAccessor {
            java.util.Objects.requireNonNull(login);
        }
        @Override public String hash() { return hash; }
    }

    public record Pin(@JsonbTypeSerializer(Hide.class) @JsonbTypeDeserializer(Reverse.class) String pin) {}

    public record PinOwnAccessor(@JsonbTypeSerializer(Hide.class) @JsonbTypeDeserializer(Reverse.class) String pin) {
        @Override public String pin() { return pin; }
    }

    public static class Hide implements JsonbSerializer<String> {
        @Override public void serialize(String s, JsonGenerator g, SerializationContext ctx) { g.write("****"); }
    }

    public static class Reverse implements JsonbDeserializer<String> {
        @Override public String deserialize(JsonParser p, DeserializationContext ctx, Type t) {
            return new StringBuilder(p.getString()).reverse().toString();
        }
    }

    public static class UpperAdapter implements JsonbAdapter<String, String> {
        @Override public String adaptToJson(String s) { return s.toUpperCase(Locale.ROOT); }
        @Override public String adaptFromJson(String s) { return s.toLowerCase(Locale.ROOT); }
    }

    @Test
    void aTransientComponentIsNotWritten() {
        assertEquals("{\"login\":\"a\"}", jsonb.toJson(new Account("a", "secret")));
    }

    @Test
    void aTransientComponentIsNotRead() {
        Account read = jsonb.fromJson("{\"login\":\"a\",\"hash\":\"x\"}", Account.class);
        assertEquals("a", read.login());
        assertNull(read.hash());
    }

    @Test
    void aRenamedComponentIsWrittenAndReadUnderItsName() {
        assertEquals("{\"full_name\":\"n\"}", jsonb.toJson(new Named("n")));
        assertEquals(new Named("n"), jsonb.fromJson("{\"full_name\":\"n\"}", Named.class));
    }

    @Test
    void anAdaptedComponentIsWrittenAndReadThroughItsAdapter() {
        assertEquals("{\"code\":\"ABC\"}", jsonb.toJson(new Upper("abc")));
        assertEquals(new Upper("abc"), jsonb.fromJson("{\"code\":\"ABC\"}", Upper.class));
    }

    @Test
    void aNillableComponentIsWrittenNull() {
        assertEquals("{\"title\":\"t\",\"note\":null}", jsonb.toJson(new Noted("t", null)));
    }

    @Test
    void theAccessorsNameWinsOverTheComponents() {
        assertEquals("{\"a\":\"x\"}", jsonb.toJson(new Conflict("x")));
        assertEquals(new Conflict("x"), jsonb.fromJson("{\"a\":\"x\",\"b\":\"y\"}", Conflict.class));
    }

    @Test
    void aCompactConstructorKeepsTheComponentTransient() {
        assertEquals("{\"login\":\"a\"}", jsonb.toJson(new Compact("a", "secret")));
        assertNull(jsonb.fromJson("{\"login\":\"a\",\"hash\":\"x\"}", Compact.class).hash());
        assertEquals("{\"login\":\"a\"}", jsonb.toJson(new CompactOwnAccessor("a", "secret")));
        assertNull(jsonb.fromJson("{\"login\":\"a\",\"hash\":\"x\"}", CompactOwnAccessor.class).hash());
    }

    /** A component's serializer and deserializer are called, as a field's or a getter's (BUG-20261212-37). */
    @Test
    void aComponentsSerializerAndDeserializerAreCalled() {
        assertEquals("{\"pin\":\"****\"}", jsonb.toJson(new Pin("1234")));
        assertEquals(new Pin("4321"), jsonb.fromJson("{\"pin\":\"1234\"}", Pin.class));
        assertEquals("{\"pin\":\"****\"}", jsonb.toJson(new PinOwnAccessor("1234")));
        assertEquals(new PinOwnAccessor("4321"), jsonb.fromJson("{\"pin\":\"1234\"}", PinOwnAccessor.class));
    }

    @Test
    void aFormattedComponentIsWrittenAndReadInItsFormat() {
        assertEquals("{\"price\":\"3.50\"}", jsonb.toJson(new Priced(3.5)));
        assertEquals(new Priced(3.5), jsonb.fromJson("{\"price\":\"3.50\"}", Priced.class));
    }
}
