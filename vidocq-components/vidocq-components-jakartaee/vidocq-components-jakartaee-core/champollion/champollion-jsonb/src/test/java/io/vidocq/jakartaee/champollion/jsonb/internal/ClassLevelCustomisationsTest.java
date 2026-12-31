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
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code @JsonbTypeAdapter}, {@code @JsonbTypeSerializer} and {@code @JsonbTypeDeserializer} on a class apply wherever
 * the class is written or read: as the root, as a member, as an element (JSON-B 3.0 §4.7.1, §4.7.2;
 * BUG-20261210-23, BUG-20261210-24, BUG-20261210-25).
 */
@DisplayName("JSON-B — adapters, serializers and deserializers declared on a class")
class ClassLevelCustomisationsTest {

    @JsonbTypeSerializer(MaskCard.class)
    public static class Card {
        public String number;

        public Card() {}

        Card(String number) { this.number = number; }
    }

    /** Masks the number of a card. */
    public static final class MaskCard implements JsonbSerializer<Card> {
        @Override
        public void serialize(Card card, JsonGenerator generator, SerializationContext ctx) {
            generator.write("****" + card.number.substring(card.number.length() - 4));
        }
    }

    public static class Wallet {
        public Card card;
        public List<Card> others;
    }

    @JsonbTypeAdapter(TokenAdapter.class)
    public static class Token {
        public String value;
    }

    /** Never writes the value of a token; reads a token from the string it was written as. */
    public static final class TokenAdapter implements JsonbAdapter<Token, String> {
        @Override
        public String adaptToJson(Token token) { return "redacted"; }

        @Override
        public Token adaptFromJson(String json) {
            Token token = new Token();
            token.value = "from:" + json;
            return token;
        }
    }

    public static class Session {
        public Token token;
    }

    @JsonbTypeDeserializer(StrictOrder.class)
    public static class Order {
        public int qty;
        public boolean approved;
    }

    /** Reads the quantity only, and refuses a negative one: {@code approved} is never taken from the client. */
    public static final class StrictOrder implements JsonbDeserializer<Order> {
        @Override
        public Order deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            Order order = new Order();
            String key = null;
            while (parser.hasNext()) {
                JsonParser.Event event = parser.next();
                if (event == JsonParser.Event.KEY_NAME) key = parser.getString();
                else if (event == JsonParser.Event.VALUE_NUMBER && "qty".equals(key)) order.qty = parser.getInt();
            }
            if (order.qty < 0) throw new JsonbException("negative quantity");
            return order;
        }
    }

    public static class Basket {
        public Order order;
    }

    @JsonbTypeSerializer(Hidden.class)
    public interface Credential {
        String password();
    }

    public record Login(String password) implements Credential {}

    /** Never writes a credential. */
    public static final class Hidden implements JsonbSerializer<Credential> {
        @Override
        public void serialize(Credential credential, JsonGenerator generator, SerializationContext ctx) {
            generator.write("hidden");
        }
    }

    public record Account(Credential credential, Login login) {}

    @JsonbTypeInfo(key = "@type", value = {
            @JsonbSubtype(alias = "order", type = TypedOrder.class),
            @JsonbSubtype(alias = "card", type = TypedCard.class),
            @JsonbSubtype(alias = "plain", type = TypedPlain.class)
    })
    public interface Item {}

    /** A subtype that declares its deserializer: it is read by it, below its discriminator too. */
    @JsonbTypeDeserializer(StrictTypedOrder.class)
    public static class TypedOrder implements Item {
        public int qty;
        public boolean approved;
    }

    /** As {@link StrictOrder}, for the subtype. */
    public static final class StrictTypedOrder implements JsonbDeserializer<TypedOrder> {
        @Override
        public TypedOrder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            Order read = new StrictOrder().deserialize(parser, ctx, rtType);
            TypedOrder order = new TypedOrder();
            order.qty = read.qty;
            return order;
        }
    }

    /** A record subtype that declares its serializer. */
    @JsonbTypeSerializer(MaskTypedCard.class)
    public record TypedCard(String number) implements Item {}

    /** Masks the number of a card subtype. */
    public static final class MaskTypedCard implements JsonbSerializer<TypedCard> {
        @Override
        public void serialize(TypedCard card, JsonGenerator generator, SerializationContext ctx) {
            generator.write("****");
        }
    }

    public record TypedPlain(String name) implements Item {}

    public record Cart(Item first, List<Item> items) {}

    /** A class base: its writer, not the class of the value, writes what a member typed by it holds. */
    @JsonbTypeInfo(key = "@k", value = @JsonbSubtype(alias = "dog", type = Dog.class))
    public static class Animal {
        public String name = "a";
    }

    @JsonbTypeSerializer(MaskDog.class)
    public static class Dog extends Animal {
        public String secret = "s3cr3t";
    }

    /** Never writes the members of a dog. */
    public static final class MaskDog implements JsonbSerializer<Dog> {
        @Override
        public void serialize(Dog dog, JsonGenerator generator, SerializationContext ctx) {
            generator.write("masked-dog");
        }
    }

    public static class Zoo {
        public Animal pet;
        public List<Animal> all;
    }

    @Test
    void a_subtype_of_a_class_base_that_declares_its_serializer_is_written_by_it() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"masked-dog\"", jsonb.toJson(new Dog(), (Type) Animal.class));
            Zoo zoo = new Zoo();
            zoo.pet = new Dog();
            zoo.all = List.of(new Dog());
            assertEquals("{\"all\":[\"masked-dog\"],\"pet\":\"masked-dog\"}", jsonb.toJson(zoo));
            zoo.pet = new Animal();
            zoo.all = null;
            assertEquals("{\"pet\":{\"name\":\"a\"}}", jsonb.toJson(zoo));
        }
    }

    @Test
    void a_subtype_that_declares_its_codec_is_mapped_by_it_below_its_type_info() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            TypedCard card = new TypedCard("4111111111111111");
            assertEquals("\"****\"", jsonb.toJson(card, (Type) Item.class));
            assertEquals("{\"first\":\"****\",\"items\":[\"****\",{\"@type\":\"plain\",\"name\":\"p\"}]}",
                    jsonb.toJson(new Cart(card, List.of(card, new TypedPlain("p")))));

            TypedOrder order = (TypedOrder) jsonb.fromJson("{\"@type\":\"order\",\"qty\":3,\"approved\":true}", Item.class);
            assertEquals(3, order.qty);
            assertFalse(order.approved, "the deserializer never takes approved");
            assertThrows(JsonbException.class,
                    () -> jsonb.fromJson("{\"@type\":\"order\",\"qty\":-5,\"approved\":true}", Item.class));
            Cart cart = jsonb.fromJson("{\"first\":{\"@type\":\"order\",\"qty\":1,\"approved\":true},"
                    + "\"items\":[{\"@type\":\"plain\",\"name\":\"p\"}]}", Cart.class);
            assertFalse(((TypedOrder) cart.first()).approved);
            assertEquals(new TypedPlain("p"), cart.items().getFirst());
            assertThrows(JsonbException.class,
                    () -> jsonb.fromJson("{\"first\":{\"@type\":\"order\",\"qty\":-1}}", Cart.class));
        }
    }

    @Test
    void an_interface_serializer_writes_the_members_the_interface_types() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Login login = new Login("pa55");
            // The member typed by the interface takes its serializer; so does the one typed by the record, which
            // implements it (BUG-20261210-104).
            assertEquals("{\"credential\":\"hidden\",\"login\":\"hidden\"}", jsonb.toJson(new Account(login, login)));
        }
    }

    @Test
    void a_class_serializer_writes_the_class_as_the_root_as_a_member_and_as_an_element() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"****1111\"", jsonb.toJson(new Card("4111111111111111")));
            Wallet wallet = new Wallet();
            wallet.card = new Card("4111111111111111");
            wallet.others = List.of(new Card("5500000000000004"));
            assertEquals("{\"card\":\"****1111\",\"others\":[\"****0004\"]}", jsonb.toJson(wallet));
        }
    }

    @Test
    void a_class_adapter_writes_and_reads_the_class_wherever_it_appears() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Token token = new Token();
            token.value = "secret-token";
            assertEquals("\"redacted\"", jsonb.toJson(token));
            Session session = new Session();
            session.token = token;
            assertEquals("{\"token\":\"redacted\"}", jsonb.toJson(session));
            assertEquals("from:abc", jsonb.fromJson("\"abc\"", Token.class).value);
            assertEquals("from:abc", jsonb.fromJson("{\"token\":\"abc\"}", Session.class).token.value);
            assertNull(jsonb.fromJson("{\"token\":null}", Session.class).token);
        }
    }

    @Test
    void a_class_deserializer_reads_the_class_as_the_root_and_as_a_member() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Order order = jsonb.fromJson("{\"qty\":3,\"approved\":true}", Order.class);
            assertEquals(3, order.qty);
            assertFalse(order.approved, "the deserializer never takes approved");
            assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"qty\":-5,\"approved\":true}", Order.class));
            Basket basket = jsonb.fromJson("{\"order\":{\"qty\":2,\"approved\":true},\"after\":1}", Basket.class);
            assertEquals(2, basket.order.qty);
            assertFalse(basket.order.approved);
            assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"order\":{\"qty\":-5}}", Basket.class));
            List<Order> orders = jsonb.fromJson("[{\"qty\":1,\"approved\":true}]",
                    TypeTokens.parameterized(List.class, Order.class));
            assertFalse(orders.getFirst().approved);
        }
    }
}
