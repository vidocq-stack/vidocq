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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * A {@code @JsonbTransient} accessor hides the field of its property, also when the field is public or shown by a
 * visibility strategy and its name does not start with a single capital-free letter: a field {@code SSN} (accessors
 * {@code getSSN}, property {@code sSN}), a field {@code eMail} or {@code _id} (accessors {@code geteMail},
 * {@code get_id}, which the JavaBeans rule names after the field).
 */
@SuppressWarnings("java:S116")
class TransientAccessorHidesFieldTest {

    public static class CapitalField {
        public String name = "n";
        public String SSN = "secret";

        @JsonbTransient public String getSSN() { return SSN; }
        @JsonbTransient public void setSSN(String v) { SSN = v; }
    }

    public static class OddNames {
        public String name = "n";
        public String eMail = "secret";
        public String _id = "secret";

        @JsonbTransient public String geteMail() { return eMail; }
        @JsonbTransient public void seteMail(String v) { eMail = v; }
        @JsonbTransient public String get_id() { return _id; }
        @JsonbTransient public void set_id(String v) { _id = v; }
    }

    public static class PrivateCapitalField {
        public String name = "n";
        private String SSN = "secret";
        private String pRole = "user";

        @JsonbTransient public String getSSN() { return SSN; }
        @JsonbTransient public void setSSN(String v) { SSN = v; }
        @JsonbTransient public String getpRole() { return pRole; }
        @JsonbTransient public void setpRole(String v) { pRole = v; }

        String ssn() { return SSN; }
        String role() { return pRole; }
    }

    public static class SetterOnly {
        public String name = "n";
        public String SSN = "kept";
        public String pRole = "user";

        @JsonbTransient public void setSSN(String v) { SSN = v; }
        @JsonbTransient public void setpRole(String v) { pRole = v; }
    }

    private static final PropertyVisibilityStrategy FIELDS = new PropertyVisibilityStrategy() {
        @Override public boolean isVisible(Field field) { return true; }
        @Override public boolean isVisible(Method method) { return false; }
    };

    private static Jsonb open(JsonbConfig config) {
        return JsonbBuilder.create(config);
    }

    @Test
    void a_transient_getter_hides_a_public_field_with_a_capital_name_on_write() throws Exception {
        try (Jsonb jsonb = open(new JsonbConfig())) {
            String json = jsonb.toJson(new CapitalField());
            assertTrue(json.contains("\"name\""), json);
            assertFalse(json.contains("secret"), json);
        }
    }

    @Test
    void a_transient_setter_hides_a_public_field_with_a_capital_name_on_read() throws Exception {
        try (Jsonb jsonb = open(new JsonbConfig())) {
            CapitalField read = jsonb.fromJson("{\"name\":\"x\",\"SSN\":\"w\",\"sSN\":\"w\"}", CapitalField.class);
            assertEquals("x", read.name);
            assertEquals("secret", read.SSN);
        }
    }

    @Test
    void a_transient_accessor_hides_a_public_field_named_like_its_javabeans_property() throws Exception {
        try (Jsonb jsonb = open(new JsonbConfig())) {
            String json = jsonb.toJson(new OddNames());
            assertTrue(json.contains("\"name\""), json);
            assertFalse(json.contains("secret"), json);
            OddNames read = jsonb.fromJson("{\"name\":\"x\",\"eMail\":\"w\",\"_id\":\"w\"}", OddNames.class);
            assertEquals("x", read.name);
            assertEquals("secret", read.eMail);
            assertEquals("secret", read._id);
        }
    }

    @Test
    void a_transient_accessor_hides_a_field_that_a_visibility_strategy_shows() throws Exception {
        try (Jsonb jsonb = open(new JsonbConfig().withPropertyVisibilityStrategy(FIELDS))) {
            String json = jsonb.toJson(new PrivateCapitalField());
            assertTrue(json.contains("\"name\""), json);
            assertFalse(json.contains("secret") || json.contains("user"), json);
            PrivateCapitalField read = jsonb.fromJson(
                    "{\"name\":\"x\",\"SSN\":\"w\",\"sSN\":\"w\",\"pRole\":\"admin\"}", PrivateCapitalField.class);
            assertEquals("x", read.name);
            assertEquals("secret", read.ssn());
            assertEquals("user", read.role());
        }
    }

    @Test
    void a_transient_setter_alone_hides_the_field_on_read() throws Exception {
        try (Jsonb jsonb = open(new JsonbConfig())) {
            SetterOnly read = jsonb.fromJson("{\"name\":\"x\",\"SSN\":\"w\",\"pRole\":\"admin\"}", SetterOnly.class);
            assertEquals("x", read.name);
            assertEquals("kept", read.SSN);
            assertEquals("user", read.pRole);
        }
    }
}
