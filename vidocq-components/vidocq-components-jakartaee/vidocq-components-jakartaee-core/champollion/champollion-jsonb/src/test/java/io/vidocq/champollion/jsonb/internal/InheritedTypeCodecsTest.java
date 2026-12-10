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
package io.vidocq.champollion.jsonb.internal;

import io.vidocq.champollion.jsonb.spi.JsonbBinding;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * BUG-20261210-104: the adapter or serializer a superclass or an interface declares writes a value of a class that
 * declares none, whatever the type it is written as. BUG-20261210-103: a type-level serializer that hands its value
 * back to the context gets it written by the mapping of its class. BUG-20261210-105: a codec a type declares, or
 * inherits, wins over one the configuration registers for a supertype of it.
 */
@DisplayName("JSON-B — type-level codecs of a supertype, and their precedence (BUG-20261210-103 to -105)")
class InheritedTypeCodecsTest {

    @JsonbTypeSerializer(Hidden.class)
    public interface Credential {
        String password();
    }

    public record Login(String user, String password) implements Credential {}

    /** Never writes a credential. */
    public static final class Hidden implements JsonbSerializer<Credential> {
        @Override
        public void serialize(Credential credential, JsonGenerator generator, SerializationContext ctx) {
            generator.write("hidden");
        }
    }

    public static class Holder {
        public Login login;
        public Object any;
        public List<Object> all;
    }

    @JsonbTypeSerializer(MaskBase.class)
    public static class Base {
        public String secret = "s3cr3t";
    }

    public static class Derived extends Base {
        public String extra = "x";
    }

    public static final class MaskBase implements JsonbSerializer<Base> {
        @Override
        public void serialize(Base base, JsonGenerator generator, SerializationContext ctx) {
            generator.write("masked");
        }
    }

    @JsonbTypeAdapter(TicketAdapter.class)
    public interface Ticketed {}

    public static class Ticket implements Ticketed {
        public String code = "T-1";
    }

    public static final class TicketAdapter implements JsonbAdapter<Ticketed, String> {
        @Override public String adaptToJson(Ticketed ticketed) { return "ticket"; }
        @Override public Ticketed adaptFromJson(String json) { return new Ticket(); }
    }

    /** Wraps a value and hands it back to its context: the common shape of a type-level serializer. */
    @JsonbTypeSerializer(Wrapping.class)
    public interface Wrapped {}

    public static class Box implements Wrapped {
        public int a;
        public Wrapped inner;

        public Box() {}

        Box(int a, Wrapped inner) {
            this.a = a;
            this.inner = inner;
        }
    }

    public static final class Wrapping implements JsonbSerializer<Wrapped> {
        @Override
        public void serialize(Wrapped value, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartObject();
            generator.write("kind", "w");
            ctx.serialize("value", value, generator);
            generator.writeEnd();
        }
    }

    /**
     * A serializer of the class itself that hands the value back to its context: it called itself until the stack
     * overflowed (BUG-20261210-103).
     */
    @JsonbTypeSerializer(Envelope.class)
    public static class Letter {
        public String to = "bob";
    }

    public static final class Envelope implements JsonbSerializer<Letter> {
        @Override
        public void serialize(Letter letter, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartObject();
            ctx.serialize("letter", letter, generator);
            generator.writeEnd();
        }
    }

    /** Registered in the configuration for every object: writes the members it is given, as most do. */
    public static final class Everything implements JsonbSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("everything");
        }
    }

    public static final class LoginInClear implements JsonbSerializer<Login> {
        @Override
        public void serialize(Login login, JsonGenerator generator, SerializationContext ctx) {
            generator.write("clear:" + login.password());
        }
    }

    /** Registered in the configuration for every object: reads whatever it is given as an empty bean. */
    public static final class ReadsNothing implements JsonbDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            return new ClassLevelCustomisationsTest.Order();
        }
    }

    @Test
    void anInterfaceSerializerWritesAClassThatImplementsIt() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Login login = new Login("bob", "pa55");
            assertEquals("\"hidden\"", jsonb.toJson(login));
            Holder holder = new Holder();
            holder.login = login;
            holder.any = login;
            holder.all = List.of(login);
            assertEquals("{\"all\":[\"hidden\"],\"any\":\"hidden\",\"login\":\"hidden\"}", jsonb.toJson(holder));
        }
    }

    @Test
    void aSuperclassSerializerWritesASubclass() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"masked\"", jsonb.toJson(new Derived()));
            assertEquals("[\"masked\"]", jsonb.toJson(List.of(new Derived())));
        }
    }

    @Test
    void anInterfaceAdapterWritesAClassThatImplementsIt() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"ticket\"", jsonb.toJson(new Ticket()));
        }
    }

    @Test
    void aSerializerThatHandsTheValueBackWritesItsMembersOnce() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Box box = new Box(1, new Box(2, null));
            String expected = "{\"kind\":\"w\",\"value\":{\"a\":1,\"inner\":{\"kind\":\"w\",\"value\":{\"a\":2}}}}";
            assertEquals(expected, jsonb.toJson(box));
            assertEquals(expected, jsonb.toJson(box, Wrapped.class));
        }
    }

    @Test
    void aSerializerOfTheClassThatHandsTheValueBackWritesItsMembers() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("{\"letter\":{\"to\":\"bob\"}}", jsonb.toJson(new Letter()));
        }
    }

    @Test
    void aTypeCodecWinsOverASerializerTheConfigurationRegistersForASupertype() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new Everything()))) {
            assertEquals("\"****1111\"", jsonb.toJson(new ClassLevelCustomisationsTest.Card("4111111111111111")));
            assertEquals("\"hidden\"", jsonb.toJson(new Login("bob", "pa55")));
            assertEquals("\"everything\"", jsonb.toJson(new Derived().extra));
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new LoginInClear()))) {
            assertEquals("\"clear:pa55\"", jsonb.toJson(new Login("bob", "pa55")),
                    "a serializer the configuration registers for the class itself still wins");
        }
    }

    @Test
    void aTypeDeserializerWinsOverOneTheConfigurationRegistersForASupertype() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(new ReadsNothing()))) {
            var order = jsonb.fromJson("{\"qty\":3,\"approved\":true}", ClassLevelCustomisationsTest.Order.class);
            assertEquals(3, order.qty, "the deserializer the class declares reads it");
            assertFalse(order.approved);
        }
    }

    /** Writes every member, the way a binding generated before the class inherited its codec would. */
    public static final class LoginBinding implements JsonbBinding<Login> {
        @Override public Class<Login> type() { return Login.class; }
        @Override public void write(JsonGenerator g, Login value) {
            g.writeStartObject();
            g.write("password", value.password());
            g.writeEnd();
        }
        @Override public Login read(JsonParser p) { throw new UnsupportedOperationException(); }
    }

    @Test
    void aGeneratedBindingDoesNotWriteATypeThatInheritsACodec() {
        ChampollionJsonb jsonb = new ChampollionJsonbBuilder().withStaticBindings(List.of(new LoginBinding()))
                .buildChampollion();
        assertEquals("\"hidden\"", jsonb.toJson(new Login("bob", "pa55")));
    }
}
