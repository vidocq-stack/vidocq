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
import jakarta.json.bind.annotation.JsonbVisibility;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The members a type read through a {@code @JsonbCreator} sets after the creator follow the
 * {@code PropertyVisibilityStrategy}, as those of a bean read through its no-arg constructor do.
 */
@DisplayName("BUG-20261212-36 — the members set after a @JsonbCreator follow the visibility strategy")
class CreatorVisibilityStrategyTest {

    /** Hides every setter and every field: only the creator parameters are read. */
    public static final class NoSettersNoFields implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return false; }
        @Override public boolean isVisible(Method method) { return !method.getName().startsWith("set"); }
    }

    /** Shows every field, hides every method. */
    public static final class AllFields implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return true; }
        @Override public boolean isVisible(Method method) { return false; }
    }

    /** A plain bean with a public setter. */
    public static class PlainAccount {
        private String name;
        private String role;
        public void setName(String name) { this.name = name; }
        public void setRole(String role) { this.role = role; }
        String name() { return name; }
        String role() { return role; }
    }

    /** The same shape, read through a creator: {@code role} is set after it by its public setter. */
    public static class CreatedAccount {
        private final String name;
        private String role;
        @JsonbCreator public CreatedAccount(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
        public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    /** A creator type with a public field set after the creator. */
    public static class CreatedWithField {
        private final String name;
        public String role;
        @JsonbCreator public CreatedWithField(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
    }

    /** A creator type with a private field that only a strategy can show. */
    public static class CreatedWithPrivateField {
        private String name;
        private String nickname;
        @JsonbCreator public CreatedWithPrivateField(@JsonbProperty("name") String name) {
            this.name = name.toUpperCase(java.util.Locale.ROOT);
        }
        String name() { return name; }
        String nickname() { return nickname; }
    }

    /** The class-level annotation, rather than the configuration, hides the setters. */
    @JsonbVisibility(NoSettersNoFields.class)
    public static class AnnotatedCreatedAccount {
        private final String name;
        private String role;
        @JsonbCreator public AnnotatedCreatedAccount(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
        public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    private static final String DOCUMENT = "{\"name\":\"alice\",\"role\":\"admin\"}";

    private static Jsonb with(PropertyVisibilityStrategy strategy) {
        return JsonbBuilder.create(new JsonbConfig().withPropertyVisibilityStrategy(strategy));
    }

    @Test
    void a_plain_bean_does_not_read_a_setter_the_strategy_hides() throws Exception {
        try (Jsonb jsonb = with(new NoSettersNoFields())) {
            PlainAccount account = jsonb.fromJson(DOCUMENT, PlainAccount.class);
            assertNull(account.role());
            assertNull(account.name());
        }
    }

    @Test
    void a_creator_type_does_not_apply_a_setter_the_strategy_hides() throws Exception {
        try (Jsonb jsonb = with(new NoSettersNoFields())) {
            CreatedAccount account = jsonb.fromJson(DOCUMENT, CreatedAccount.class);
            assertEquals("alice", account.getName());
            assertNull(account.role());
        }
    }

    @Test
    void a_creator_type_does_not_apply_a_setter_its_class_level_strategy_hides() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            AnnotatedCreatedAccount account = jsonb.fromJson(DOCUMENT, AnnotatedCreatedAccount.class);
            assertEquals("alice", account.getName());
            assertNull(account.role());
        }
    }

    @Test
    void a_creator_type_does_not_set_a_public_field_the_strategy_hides() throws Exception {
        try (Jsonb jsonb = with(new NoSettersNoFields())) {
            CreatedWithField value = jsonb.fromJson(DOCUMENT, CreatedWithField.class);
            assertEquals("alice", value.getName());
            assertNull(value.role);
        }
    }

    @Test
    void a_creator_type_applies_a_setter_whose_field_the_strategy_shows() throws Exception {
        try (Jsonb jsonb = with(new AllFields())) {
            CreatedAccount account = jsonb.fromJson(DOCUMENT, CreatedAccount.class);
            assertEquals("admin", account.role());
        }
    }

    @Test
    void a_creator_type_sets_a_private_field_the_strategy_shows() throws Exception {
        try (Jsonb jsonb = with(new AllFields())) {
            CreatedWithPrivateField value = jsonb.fromJson("{\"name\":\"alice\",\"nickname\":\"al\"}",
                    CreatedWithPrivateField.class);
            assertEquals("al", value.nickname());
        }
    }

    @Test
    void a_private_field_of_a_creator_parameter_is_left_to_the_creator() throws Exception {
        try (Jsonb jsonb = with(new AllFields())) {
            CreatedWithPrivateField value = jsonb.fromJson("{\"name\":\"alice\"}", CreatedWithPrivateField.class);
            assertEquals("ALICE", value.name());
        }
    }

    @Test
    void without_a_strategy_a_creator_type_still_applies_its_public_setters_and_fields() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("admin", jsonb.fromJson(DOCUMENT, CreatedAccount.class).role());
            assertEquals("admin", jsonb.fromJson(DOCUMENT, CreatedWithField.class).role);
            assertNull(jsonb.fromJson("{\"name\":\"a\",\"nickname\":\"al\"}", CreatedWithPrivateField.class).nickname());
        }
    }
}
