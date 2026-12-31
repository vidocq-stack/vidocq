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

import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-104: the adapter or serializer a superclass or an interface declares writes a value of a class that
 * declares none, whatever the type it is written as. BUG-20261210-103: a type-level serializer that hands its value
 * back to the context gets it written by the mapping of its class. BUG-20261210-105: a codec a type declares, or
 * inherits, wins over one the configuration registers for a supertype of it. BUG-20261210-117: one the configuration
 * registers for a class writes it wherever it appears. BUG-20261210-118: two unrelated interface codecs are refused.
 */
@DisplayName("JSON-B — type-level codecs of a supertype, and their precedence (BUG-20261210-103 to -105, -117, -118)")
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

    /** A serializer that hands its value back without a key, beside other values with and without one. */
    @JsonbTypeSerializer(Listing.class)
    public static class Entry {
        public int id = 7;
        public Entry next;
    }

    public static final class Listing implements JsonbSerializer<Entry> {
        @Override
        public void serialize(Entry entry, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartArray();
            ctx.serialize(entry, generator);
            ctx.serialize("label", generator);
            generator.writeStartObject();
            ctx.serialize("next", entry.next, generator);
            generator.writeEnd();
            generator.writeEnd();
        }
    }

    /** An abstract class whose serializer wraps the value of a subclass and hands it back. */
    @JsonbTypeSerializer(Labelling.class)
    public abstract static class Shape {
        public String name = "shape";
    }

    public static class Circle extends Shape {
        public int radius = 2;
    }

    public static final class Labelling implements JsonbSerializer<Shape> {
        @Override
        public void serialize(Shape shape, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartObject();
            ctx.serialize("shape", shape, generator);
            generator.writeEnd();
        }
    }

    public static class Drawing {
        public Shape main = new Circle();
        public Circle other = new Circle();
    }

    /** A polymorphic type whose subtype declares a serializer that hands the value back. */
    @jakarta.json.bind.annotation.JsonbTypeInfo({
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "cat", type = Cat.class)})
    public interface Animal {}

    @JsonbTypeSerializer(Tagging.class)
    public static class Cat implements Animal {
        public String name = "tom";
    }

    public static final class Tagging implements JsonbSerializer<Cat> {
        @Override
        public void serialize(Cat cat, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartObject();
            generator.write("tag", 1);
            ctx.serialize("cat", cat, generator);
            generator.writeEnd();
        }
    }

    public static class Zoo {
        public Animal animal = new Cat();
        public Cat cat = new Cat();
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

    /** Wraps any value and hands it back to its context. */
    public static final class Wrap implements JsonbSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator generator, SerializationContext ctx) {
            generator.writeStartObject();
            ctx.serialize("wrapped", value, generator);
            generator.writeEnd();
        }
    }

    /** Never writes the value. */
    public static final class Mask implements JsonbSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("hidden");
        }
    }

    @JsonbTypeSerializer(Wrap.class)
    public interface Veiled {}

    @JsonbTypeSerializer(Mask.class)
    public static class VeiledSecret implements Veiled {
        public String password = "pa55";
    }

    @JsonbTypeSerializer(Wrap.class)
    public abstract static class VeiledBase {}

    @JsonbTypeSerializer(Mask.class)
    public static class BaseSecret extends VeiledBase {
        public String password = "pa55";
    }

    @JsonbTypeSerializer(Wrap.class)
    public static class VeiledConcrete {
        public String v = "x";
    }

    @JsonbTypeSerializer(Mask.class)
    public static class ConcreteSecret extends VeiledConcrete {
        public String password = "pa55";
    }

    public static class ConcreteSub extends VeiledConcrete {
        public String extra = "e";
    }

    @jakarta.json.bind.annotation.JsonbTypeInfo(key = "@k", value = {
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "dog", type = PetSecret.class)})
    @JsonbTypeSerializer(Wrap.class)
    public interface VeiledPet {}

    @JsonbTypeSerializer(Mask.class)
    public static class PetSecret implements VeiledPet {
        public String password = "pa55";
    }

    public static class Veils {
        public Veiled veiled = new VeiledSecret();
        public List<Veiled> list = List.of(new VeiledSecret());
        public VeiledBase base = new BaseSecret();
        public VeiledConcrete concrete = new ConcreteSecret();
        public VeiledPet pet = new PetSecret();
        public VeiledConcrete sub = new ConcreteSub();
    }

    /** A polymorphic interface whose serializer wraps the value of a subtype and hands it back. */
    @jakarta.json.bind.annotation.JsonbTypeInfo({
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "cat", type = WrappedCat.class)})
    @JsonbTypeSerializer(Wrap.class)
    public interface WrappedAnimal {}

    public static class WrappedCat implements WrappedAnimal {
        public String password = "pa55";
    }

    /** The same, on an abstract class. */
    @jakarta.json.bind.annotation.JsonbTypeInfo({
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "pet", type = KeptPet.class)})
    @JsonbTypeSerializer(Wrap.class)
    public abstract static class WrappedPet {}

    public static class KeptPet extends WrappedPet {
        public String password = "pa55";
    }

    /** A polymorphic interface without a codec. */
    @jakarta.json.bind.annotation.JsonbTypeInfo({
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "cat", type = PlainCat.class)})
    public interface PlainAnimal {}

    public static class PlainCat implements PlainAnimal {
        public String password = "pa55";
    }

    public static class Pets {
        public WrappedAnimal animal = new WrappedCat();
        public List<WrappedAnimal> animals = List.of(new WrappedCat());
        public WrappedPet pet = new KeptPet();
        public PlainAnimal plain = new PlainCat();
    }

    /** Registered in the configuration for a subtype: never writes it. */
    public static final class HidesCat implements JsonbSerializer<WrappedCat> {
        @Override
        public void serialize(WrappedCat cat, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg");
        }
    }

    public static final class HidesPet implements JsonbSerializer<KeptPet> {
        @Override
        public void serialize(KeptPet pet, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg");
        }
    }

    public static final class HidesPlainCat implements JsonbSerializer<PlainCat> {
        @Override
        public void serialize(PlainCat cat, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg");
        }
    }

    public static final class AdaptsCat implements JsonbAdapter<WrappedCat, String> {
        @Override public String adaptToJson(WrappedCat cat) { return "cfg"; }
        @Override public WrappedCat adaptFromJson(String json) { return new WrappedCat(); }
    }

    /** An interface whose serializer wraps; a class below it is below a {@code @JsonbTypeInfo} of its superclass. */
    @JsonbTypeSerializer(Wrap.class)
    public interface Enveloped {}

    @jakarta.json.bind.annotation.JsonbTypeInfo({
            @jakarta.json.bind.annotation.JsonbSubtype(alias = "acc", type = Acc.class)})
    public abstract static class Account implements Enveloped {}

    public static class Acc extends Account {
        public String v = "acc";
    }

    public static class Accounts {
        public Enveloped one = new Acc();
        public List<Enveloped> all = List.of(new Acc());
    }

    /** Masks, on an interface unrelated to {@link Veiled}. */
    @JsonbTypeSerializer(Mask.class)
    public interface Masked {}

    /** Inherits a serializer from each of two unrelated interfaces. */
    public static class TwoCodecs implements Veiled, Masked {
        public String password = "pa55";
    }

    public static class TwoCodecsHolder {
        public Veiled veiled = new TwoCodecs();
    }

    /** Masks, on an interface that extends the wrapping {@link Veiled}. */
    @JsonbTypeSerializer(Mask.class)
    public interface CloserVeil extends Veiled {}

    /** Lists the wrapping interface first: the closer one, which extends it, still writes it. */
    public static class Closer implements Veiled, CloserVeil {
        public String password = "pa55";
    }

    /** A bean holding a record that inherits a codec, and one holding that bean through a getter. */
    public static class Visit {
        public Session session = new Session("eve", new Login("eve", "pa55"));
    }

    public static class Lobby {
        private final List<Visit> visits = List.of(new Visit());

        public List<Visit> getVisits() {
            return visits;
        }
    }

    public static class Guest {
        public String who = "eve";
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
    void aSerializerThatHandsTheValueBackWithoutAKeyWritesItsMembersAndOtherValuesThroughTheContext()
            throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Entry entry = new Entry();
            entry.next = new Entry();
            assertEquals("[{\"id\":7,\"next\":[{\"id\":7},\"label\",{\"next\":null}]},\"label\",{\"next\":"
                    + "[{\"id\":7},\"label\",{\"next\":null}]}]", jsonb.toJson(entry));
        }
    }

    @Test
    void anAbstractClassSerializerThatHandsTheValueBackWritesTheMembersOfItsClassOnce() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String circle = "{\"shape\":{\"name\":\"shape\",\"radius\":2}}";
            assertEquals(circle, jsonb.toJson(new Circle()));
            assertEquals(circle, jsonb.toJson(new Circle(), Shape.class));
            assertEquals("{\"main\":" + circle + ",\"other\":" + circle + "}", jsonb.toJson(new Drawing()));
        }
    }

    @Test
    void aSubtypeSerializerThatHandsTheValueBackWritesItsDiscriminatorsAndMembersOnce() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String cat = "{\"tag\":1,\"cat\":{\"@type\":\"cat\",\"name\":\"tom\"}}";
            assertEquals(cat, jsonb.toJson(new Cat()));
            assertEquals(cat, jsonb.toJson(new Cat(), Animal.class));
            assertEquals("{\"animal\":" + cat + ",\"cat\":" + cat + "}", jsonb.toJson(new Zoo()));
        }
    }

    /**
     * The serializer of a supertype hands back a value whose class declares a closer serializer: the closer one writes
     * it, as when the value is written as its class, not the members it hides.
     */
    @Test
    void aValueHandedBackByTheSerializerOfASupertypeGoesThroughTheSerializerOfItsClass() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String wrapped = "{\"wrapped\":\"hidden\"}";
            String json = jsonb.toJson(new Veils());
            assertFalse(json.contains("pa55"), json);
            assertEquals("{\"base\":" + wrapped + ",\"concrete\":" + wrapped + ",\"list\":[" + wrapped + "],\"pet\":"
                    + wrapped + ",\"sub\":{\"wrapped\":{\"v\":\"x\",\"extra\":\"e\"}},\"veiled\":" + wrapped + "}", json);
            assertEquals(wrapped, jsonb.toJson(new VeiledSecret(), Veiled.class));
            assertEquals(wrapped, jsonb.toJson(new BaseSecret(), VeiledBase.class));
            assertEquals(wrapped, jsonb.toJson(new ConcreteSecret(), VeiledConcrete.class));
            assertEquals(wrapped, jsonb.toJson(new PetSecret(), VeiledPet.class));
            assertEquals("\"hidden\"", jsonb.toJson(new PetSecret()));
        }
    }

    /** A value of a subclass written as a concrete class whose serializer hands it back keeps its own members. */
    @Test
    void aSubclassHandedBackByTheSerializerOfItsSuperclassWritesItsOwnMembers() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String sub = "{\"wrapped\":{\"v\":\"x\",\"extra\":\"e\"}}";
            assertEquals(sub, jsonb.toJson(new ConcreteSub()));
            assertEquals(sub, jsonb.toJson(new ConcreteSub(), VeiledConcrete.class));
            assertEquals("[" + sub + "]", jsonb.toJson(List.of(new ConcreteSub()),
                    TypeTokens.parameterized(List.class, VeiledConcrete.class)));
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

    public record Session(String who, Login login) {}

    public record Roster(java.util.Map<String, List<Session>> teams) {}

    public record Plain(String who) {}

    /** Writes a fixed document, the way a binding compiled apart writes what it holds by its own bindings. */
    private record FixedBinding<T>(Class<T> type, String json) implements JsonbBinding<T> {
        @Override public void write(JsonGenerator g, T value) {
            g.writeStartObject();
            g.write("binding", json);
            g.writeEnd();
        }
        @Override public T read(JsonParser p) { throw new UnsupportedOperationException(); }
    }

    /**
     * A binding of a record that holds, at any depth, a record or an enum taking a codec is not used: it calls the
     * binding of what it holds directly, past the codec (BUG-20261210-109).
     */
    @Test
    void aGeneratedBindingOfARecordHoldingATypeThatTakesACodecIsNotUsed() {
        ChampollionJsonb jsonb = new ChampollionJsonbBuilder().withStaticBindings(List.of(
                new FixedBinding<>(Session.class, "session"), new FixedBinding<>(Roster.class, "roster"),
                new FixedBinding<>(Plain.class, "plain"))).buildChampollion();
        Session session = new Session("eve", new Login("eve", "pa55"));
        assertEquals("{\"who\":\"eve\",\"login\":\"hidden\"}", jsonb.toJson(session));
        assertEquals("{\"teams\":{\"a\":[{\"who\":\"eve\",\"login\":\"hidden\"}]}}",
                jsonb.toJson(new Roster(java.util.Map.of("a", List.of(session)))));
        assertEquals("{\"binding\":\"plain\"}", jsonb.toJson(new Plain("eve")));
    }

    /**
     * A generated binding of a bean that holds, through its fields or getters, a record that takes a codec is not used
     * either: a REST binding calls the binding of what it holds directly (BUG-20261210-109).
     */
    @Test
    void aGeneratedBindingOfABeanHoldingATypeThatTakesACodecIsNotUsed() {
        ChampollionJsonb jsonb = new ChampollionJsonbBuilder().withStaticBindings(List.of(
                new FixedBinding<>(Visit.class, "visit"), new FixedBinding<>(Lobby.class, "lobby"),
                new FixedBinding<>(Guest.class, "guest"))).buildChampollion();
        String visit = "{\"session\":{\"who\":\"eve\",\"login\":\"hidden\"}}";
        assertEquals(visit, jsonb.toJson(new Visit()));
        assertEquals("{\"visits\":[" + visit + "]}", jsonb.toJson(new Lobby()));
        assertEquals("{\"binding\":\"guest\"}", jsonb.toJson(new Guest()));
    }

    /**
     * A serializer or an adapter the configuration registers for a subtype below a {@code @JsonbTypeInfo} writes it
     * when it is written as its supertype, and when the serializer of the supertype hands it back
     * (BUG-20261210-104, BUG-20261210-117).
     */
    @Test
    void aCodecTheConfigurationRegistersForASubtypeWritesItAsItsPolymorphicSupertype() throws Exception {
        String wrapped = "{\"wrapped\":\"cfg\"}";
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new HidesCat(), new HidesPet(),
                new HidesPlainCat()))) {
            assertEquals(wrapped, jsonb.toJson(new WrappedCat(), WrappedAnimal.class));
            assertEquals(wrapped, jsonb.toJson(new KeptPet(), WrappedPet.class));
            assertEquals("\"cfg\"", jsonb.toJson(new PlainCat(), PlainAnimal.class));
            assertEquals("\"cfg\"", jsonb.toJson(new WrappedCat()));
            assertEquals("{\"animal\":" + wrapped + ",\"animals\":[" + wrapped + "],\"pet\":" + wrapped
                    + ",\"plain\":\"cfg\"}", jsonb.toJson(new Pets()));
            assertEquals("[" + wrapped + "]", jsonb.toJson(List.of(new WrappedCat()),
                    TypeTokens.parameterized(List.class, WrappedAnimal.class)));
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new AdaptsCat()))) {
            assertEquals(wrapped, jsonb.toJson(new WrappedCat(), WrappedAnimal.class));
        }
    }

    public static final class HidesGuest implements JsonbSerializer<Guest> {
        @Override
        public void serialize(Guest guest, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg");
        }
    }

    public static class Anything {
        public Object any = new Guest();
        public List<Object> all = List.of(new Guest());
    }

    /**
     * A serializer the configuration registers for a class writes a value of it written as {@code Object}: the runtime
     * took the writer of the class, past the configuration (BUG-20261210-117).
     */
    @Test
    void aSerializerTheConfigurationRegistersForAClassWritesAValueWrittenAsObject() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new HidesGuest()))) {
            assertEquals("{\"all\":[\"cfg\"],\"any\":\"cfg\"}", jsonb.toJson(new Anything()));
        }
    }

    /** A value whose class is below a {@code @JsonbTypeInfo} goes through the serializer it inherits once. */
    @Test
    void aSerializerHandsBackAValueBelowATypeInfoOfItsClassOnce() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String acc = "{\"wrapped\":{\"@type\":\"acc\",\"v\":\"acc\"}}";
            assertEquals(acc, jsonb.toJson(new Acc()));
            assertEquals(acc, jsonb.toJson(new Acc(), Enveloped.class));
            assertEquals(acc, jsonb.toJson(new Acc(), Account.class));
            assertEquals("{\"all\":[" + acc + "],\"one\":" + acc + "}", jsonb.toJson(new Accounts()));
        }
    }

    /**
     * A class that inherits a type-level codec from two unrelated interfaces is refused: the first one listed wrote
     * it, and the other was ignored, the one that masks it among them (BUG-20261210-118). An interface that extends
     * another is closer to the class: its codec wins.
     */
    @Test
    void aClassInheritingCodecsFromTwoUnrelatedInterfacesIsRefused() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            for (Object value : List.<Object>of(new TwoCodecs(), new TwoCodecsHolder())) {
                var e = assertThrows(JsonbException.class,
                        () -> jsonb.toJson(value));
                assertTrue(e.getMessage().contains(Veiled.class.getName()), e.getMessage());
                assertTrue(e.getMessage().contains(Masked.class.getName()), e.getMessage());
            }
            TwoCodecs two = new TwoCodecs();
            assertThrows(JsonbException.class, () -> jsonb.toJson(two, Veiled.class));
            assertEquals("\"hidden\"", jsonb.toJson(new Closer()));
            assertEquals("{\"wrapped\":\"hidden\"}", jsonb.toJson(new Closer(), Veiled.class));
        }
        ChampollionJsonb withBinding = new ChampollionJsonbBuilder().withStaticBindings(List.of(
                new FixedBinding<>(TwoCodecs.class, "two"))).buildChampollion();
        TwoCodecs two = new TwoCodecs();
        assertThrows(JsonbException.class, () -> withBinding.toJson(two),
                "a generated binding does not write it either");
    }

    /** Registered in the configuration for exactly the class that inherits two codecs. */
    public static final class TwoCodecsInClear implements JsonbSerializer<TwoCodecs> {
        @Override
        public void serialize(TwoCodecs value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg");
        }
    }

    /** A serializer the configuration registers for the class itself writes a class that inherits two codecs. */
    @Test
    void aSerializerTheConfigurationRegistersForAClassInheritingTwoCodecsWritesIt() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new TwoCodecsInClear()))) {
            assertEquals("\"cfg\"", jsonb.toJson(new TwoCodecs()));
            assertEquals("[\"cfg\"]", jsonb.toJson(List.of(new TwoCodecs())));
            assertEquals("{\"veiled\":{\"wrapped\":\"cfg\"}}", jsonb.toJson(new TwoCodecsHolder()));
        }
    }

    /** An enum whose first constant has a body: the class of that constant is a subclass of the enum. */
    public enum Grade {
        A {
            @Override
            public String toString() {
                return "a";
            }
        },
        B
    }

    public static class Grades {
        public Object any = Grade.A;
        public List<Object> all = List.of(Grade.A, Grade.B);
    }

    /**
     * A constant with a body is written by its name, written by its class: it failed with "module java.base does not
     * open sun.reflect.annotation", mapped as a bean (BUG-20261210-119).
     */
    @Test
    void anEnumConstantWithABodyIsWrittenByItsName() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"A\"", jsonb.toJson(Grade.A));
            assertEquals("\"A\"", jsonb.toJson(Grade.A, Object.class));
            assertEquals("{\"all\":[\"A\",\"B\"],\"any\":\"A\"}", jsonb.toJson(new Grades()));
        }
    }

    @Test
    void aGeneratedBindingDoesNotWriteATypeThatInheritsACodec() {
        ChampollionJsonb jsonb = new ChampollionJsonbBuilder().withStaticBindings(List.of(new LoginBinding()))
                .buildChampollion();
        assertEquals("\"hidden\"", jsonb.toJson(new Login("bob", "pa55")));
    }
}
