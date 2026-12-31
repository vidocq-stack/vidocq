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
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A class below a {@code @JsonbTypeInfo} type maps the same members as the same class on its own: what the
 * application hides stays hidden on write and is never bound on read (BUG-20261210-21, BUG-20261210-22).
 */
@DisplayName("JSON-B — a @JsonbTypeInfo subtype maps the members of an ordinary bean")
class PolymorphicSubtypeMembersTest {

    @JsonbTypeInfo(key = "@type", value = {
            @JsonbSubtype(alias = "user", type = User.class),
            @JsonbSubtype(alias = "made", type = Made.class),
            @JsonbSubtype(alias = "point", type = Point.class)
    })
    public interface Account {}

    /** Hides {@code admin} (transient getter and setter), {@code role} (transient field), {@code pin} (transient). */
    public static class PlainUser {
        private String name;
        private boolean admin;
        @JsonbTransient
        private String role;
        private transient String pin;
        private String secret;
        private String card;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        @JsonbTransient
        public boolean isAdmin() { return admin; }
        @JsonbTransient
        public void setAdmin(boolean admin) { this.admin = admin; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        public String getPin() { return pin; }
        public void setPin(String pin) { this.pin = pin; }
        /** Hidden by {@link HideSecrets} when the configuration sets it. */
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        @JsonbTypeSerializer(Mask.class)
        @JsonbProperty("card_number")
        public String getCard() { return card; }
        public void setCard(String card) { this.card = card; }
    }

    /** The same members, below {@link Account}. */
    public static class User extends PlainUser implements Account {}

    /** A creator-built subtype: the creator path is shared by both mappings. */
    public static final class Made implements Account {
        private final String label;

        @JsonbCreator
        public Made(@JsonbProperty("label") String label) { this.label = label; }

        public String getLabel() { return label; }
    }

    public record Point(int x, int y) implements Account {}

    /** Writes every value it is given as four stars. */
    public static final class Mask implements JsonbSerializer<String> {
        @Override
        public void serialize(String value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("****");
        }
    }

    /** Hides every field and method whose name mentions a secret. */
    public static final class HideSecrets implements PropertyVisibilityStrategy {
        @Override
        public boolean isVisible(Field field) { return !field.getName().contains("ecret"); }

        @Override
        public boolean isVisible(Method method) {
            return !method.getName().contains("ecret") && java.lang.reflect.Modifier.isPublic(method.getModifiers());
        }
    }

    private static <T extends PlainUser> T filled(T user) {
        user.setName("bob");
        user.setAdmin(true);
        user.setRole("root");
        user.setPin("1234");
        user.setSecret("s3cr3t");
        user.setCard("4111111111111111");
        return user;
    }

    private static final String HOSTILE = "\"name\":\"eve\",\"admin\":true,\"role\":\"root\",\"pin\":\"9999\","
            + "\"secret\":\"stolen\",\"card_number\":\"5500\"}";

    /** The start of an object of the {@link User} subtype: its discriminator. */
    private static final String USER = "{\"@type\":\"user\",";

    /** The members of an object written or read without a discriminator, after the subtype's discriminator. */
    private static String asUser(String plain) {
        return USER + plain.substring(1);
    }

    @Test
    void a_subtype_writes_the_members_of_the_same_bean_without_a_type_info() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String plain = jsonb.toJson(filled(new PlainUser()));
            assertEquals("{\"card_number\":\"****\",\"name\":\"bob\",\"secret\":\"s3cr3t\"}", plain);
            assertEquals(asUser(plain), jsonb.toJson(filled(new User()), (Type) Account.class));
            assertEquals(asUser(plain), jsonb.toJson(filled(new User())));
        }
    }

    @Test
    void a_subtype_reads_only_the_members_the_same_bean_reads() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            PlainUser plain = jsonb.fromJson("{" + HOSTILE, PlainUser.class);
            assertHiddenNotBound(plain);
            assertEquals("stolen", plain.getSecret());
            User asBase = assertInstanceOf(User.class, jsonb.fromJson(USER + HOSTILE, Account.class));
            assertHiddenNotBound(asBase);
            assertEquals("stolen", asBase.getSecret());
            User asSubtype = jsonb.fromJson(USER + HOSTILE, User.class);
            assertHiddenNotBound(asSubtype);
        }
    }

    private static void assertHiddenNotBound(PlainUser user) {
        assertEquals("eve", user.getName());
        assertFalse(user.isAdmin(), "a @JsonbTransient getter and setter keep their property unbound");
        assertNull(user.getRole(), "a @JsonbTransient field keeps its property unbound");
        assertNull(user.getPin(), "a transient field keeps its property unbound");
        assertEquals("5500", user.getCard(), "the member is read under its @JsonbProperty name");
    }

    @Test
    void a_visibility_strategy_hides_the_members_of_a_subtype_too() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withPropertyVisibilityStrategy(new HideSecrets()))) {
            String plain = jsonb.toJson(filled(new PlainUser()));
            assertFalse(plain.contains("s3cr3t"), plain);
            assertEquals(asUser(plain), jsonb.toJson(filled(new User()), (Type) Account.class));
            User read = assertInstanceOf(User.class, jsonb.fromJson(USER + HOSTILE, Account.class));
            assertNull(read.getSecret(), "a member the strategy hides is not bound");
        }
    }

    @Test
    void the_other_subtypes_keep_their_mapping() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            List<Account> accounts = List.of(new Made("m"), new Point(1, 2));
            Type listOfAccounts = TypeTokens.parameterized(List.class, Account.class);
            String json = jsonb.toJson(accounts, listOfAccounts);
            assertEquals("[{\"@type\":\"made\",\"label\":\"m\"},{\"@type\":\"point\",\"x\":1,\"y\":2}]", json);
            List<Account> back = jsonb.fromJson(json, listOfAccounts);
            assertEquals("m", assertInstanceOf(Made.class, back.get(0)).getLabel());
            assertEquals(new Point(1, 2), back.get(1));
            // Read twice: the reader of each subtype is built once and kept.
            assertEquals(back.get(1), jsonb.fromJson(jsonb.toJson(new Point(1, 2)), Account.class));
        }
    }
}
