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

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code @JsonbTransient} on an accessor stays on its property when a subclass overrides the accessor, or a class
 * implements it, without repeating the annotation (BUG-20261205-102): the override inherits it as it inherits
 * {@code @JsonbProperty} and the formats.
 */
@DisplayName("JSON-B — @JsonbTransient on an overridden or implemented accessor")
class InheritedTransientTest {

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    public static class TokenBase {
        public String name = "n";
        private String token = "base-token";
        @JsonbTransient public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        String token() { return token; }
    }

    /** Overrides the transient getter without the annotation. */
    public static class TokenSub extends TokenBase {
        @Override public String getToken() { return "sub-token"; }
    }

    public interface Secretive {
        @JsonbTransient String getSecret();
    }

    /** Implements an interface getter that is transient. */
    public static class WithSecret implements Secretive {
        public String name = "n";
        @Override public String getSecret() { return "iface-secret"; }
    }

    public static class RoleBase {
        private String role;
        @JsonbTransient public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    /** Overrides the transient setter without the annotation. */
    public static class RoleSub extends RoleBase {
        @Override public void setRole(String role) { super.setRole(role); }
    }

    /** A transient setter of a type read through a {@code @JsonbCreator}. */
    public static class CreatedBase {
        private final String name;
        private String role;
        CreatedBase(String name) { this.name = name; }
        public String getName() { return name; }
        @JsonbTransient public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    public static class CreatedSub extends CreatedBase {
        @JsonbCreator public CreatedSub(@JsonbProperty("name") String name) { super(name); }
        @Override public void setRole(String role) { super.setRole(role); }
    }

    @JsonbTypeInfo(key = "@k", value = @JsonbSubtype(alias = "sub", type = PolySub.class))
    public static class PolyBase {
        public String name = "n";
        @JsonbTransient public String getToken() { return "base-token"; }
    }

    /** A subtype of a polymorphic type: written by the polymorphic writer. */
    public static class PolySub extends PolyBase {
        @JsonbTransient private String pin = "1234";
        @Override public String getToken() { return "sub-token"; }
        public String getPin() { return pin; }
    }

    public interface HasPin {
        @JsonbTransient String pin();
    }

    /** A record whose accessor implements a transient interface method. */
    public record Card(String name, String pin) implements HasPin {}

    @Test
    void a_record_accessor_that_implements_a_transient_method_is_neither_written_nor_read() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new Card("n", "1234")));
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"pin\":\"1234\"}", Card.class).pin());
    }

    @Test
    void an_override_of_a_transient_getter_is_not_written() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new TokenBase()));
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new TokenSub()));
    }

    @Test
    void an_override_of_a_transient_getter_is_not_read() {
        assertEquals("base-token", jsonb.fromJson("{\"token\":\"x\"}", TokenSub.class).token());
    }

    @Test
    void an_implementation_of_a_transient_interface_getter_is_not_written() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new WithSecret()));
    }

    @Test
    void an_override_of_a_transient_setter_is_not_read() {
        assertNull(jsonb.fromJson("{\"role\":\"admin\"}", RoleBase.class).role());
        assertNull(jsonb.fromJson("{\"role\":\"admin\"}", RoleSub.class).role());
    }

    @Test
    void an_override_of_a_transient_setter_is_not_read_after_a_creator() {
        CreatedSub read = jsonb.fromJson("{\"name\":\"bob\",\"role\":\"admin\"}", CreatedSub.class);
        assertEquals("bob", read.getName());
        assertNull(read.role());
    }

    /** The polymorphic writer hides what the plain writer hides: here also a getter over a transient field. */
    @Test
    void the_polymorphic_writer_does_not_write_an_override_of_a_transient_getter() {
        assertEquals("{\"@k\":\"sub\",\"name\":\"n\"}", jsonb.toJson(new PolySub(), (Type) PolyBase.class));
    }
}
