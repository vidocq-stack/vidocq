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

    // ----- Generic declarations: the override's erased parameter types differ from the overridden method's -----

    public static class Entity<I> {
        protected I id;
        public I getId() { return id; }
        @JsonbTransient public void setId(I id) { this.id = id; }
    }

    public static class User extends Entity<Long> {
        public String name;
        @Override public void setId(Long id) { this.id = id; }
    }

    public interface HasRole<T> {
        @JsonbTransient void setRole(T role);
    }

    public static class Member implements HasRole<String> {
        private String role;
        public String name;
        public String getRole() { return role; }
        @Override public void setRole(String role) { this.role = role; }
    }

    public static class CreatedUser extends Entity<Long> {
        private final String name;
        @JsonbCreator public CreatedUser(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
        @Override public void setId(Long id) { this.id = id; }
    }

    public interface HasKey<T> {
        @JsonbTransient T key();
    }

    public record Keyed(String name, String key) implements HasKey<String> {}

    @Test
    void an_override_of_a_generic_transient_setter_is_not_read() {
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"id\":42}", User.class).getId());
    }

    @Test
    void an_implementation_of_a_generic_transient_interface_setter_is_not_read() {
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"role\":\"admin\"}", Member.class).getRole());
    }

    @Test
    void an_override_of_a_generic_transient_setter_is_not_read_after_a_creator() {
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"id\":42}", CreatedUser.class).getId());
    }

    @Test
    void a_record_accessor_that_implements_a_generic_transient_method_is_hidden() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new Keyed("n", "k3y")));
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"key\":\"k3y\"}", Keyed.class).key());
    }

    // ----- A method the bound type makes implement a transient interface method -----

    public static class PlainBase {
        private String secret = "s3cr3t";
        public String getName() { return "n"; }
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        String secret() { return secret; }
    }

    /** Inherits {@code getSecret()} from {@code PlainBase}, which implements {@code Secretive.getSecret()} here. */
    public static class InheritsSecret extends PlainBase implements Secretive {}

    @Test
    void an_inherited_implementation_of_a_transient_interface_getter_is_hidden() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new InheritsSecret()));
        assertEquals("s3cr3t", jsonb.fromJson("{\"secret\":\"x\"}", InheritsSecret.class).secret());
        assertEquals("{\"name\":\"n\",\"secret\":\"s3cr3t\"}", jsonb.toJson(new PlainBase()));
    }

    public interface Hidden {
        @JsonbTransient String getCode();
    }

    public interface Named {
        String getCode();
    }

    public static class BothCodes implements Named, Hidden {
        @Override public String getCode() { return "c0de"; }
        public String getName() { return "n"; }
    }

    public abstract static class Hashed {
        @JsonbTransient public abstract String getHash();
        public String getName() { return "n"; }
    }

    public static class Concrete extends Hashed {
        @Override public String getHash() { return "h4sh"; }
    }

    @Test
    void one_transient_declaration_among_several_hides_the_property() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new BothCodes()));
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new Concrete()));
    }

    // ----- What a method does not override does not hide it -----

    public interface WithStatic {
        @JsonbTransient static String getLabel() { return "static"; }
    }

    public static class Labelled implements WithStatic {
        public String getLabel() { return "visible"; }
    }

    /** {@code getCode()} does not override the package-private one of a superclass in another package. */
    public static class OtherPackage extends io.vidocq.jakartaee.champollion.jsonb.spi.PackagePrivateTransientBase {
        public String getCode() { return "visible"; }
    }

    @Test
    void a_static_transient_interface_method_does_not_hide_an_instance_getter() {
        assertEquals("{\"label\":\"visible\"}", jsonb.toJson(new Labelled()));
    }

    @Test
    void a_package_private_transient_method_of_another_package_does_not_hide_a_public_getter() {
        assertEquals("{\"code\":\"visible\"}", jsonb.toJson(new OtherPackage()));
    }

    // ----- A transient getter hides the property on read, whatever path reads it -----

    public static class CreatedAccount {
        private final String name;
        private String role;
        @JsonbCreator public CreatedAccount(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
        @JsonbTransient public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    public static class CreatedWithTransientField {
        private final String name;
        private transient String role;
        @JsonbCreator public CreatedWithTransientField(@JsonbProperty("name") String name) { this.name = name; }
        public String getName() { return name; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        String role() { return role; }
    }

    public static class AllVisible implements jakarta.json.bind.config.PropertyVisibilityStrategy {
        @Override public boolean isVisible(java.lang.reflect.Field field) { return true; }
        @Override public boolean isVisible(java.lang.reflect.Method method) { return true; }
    }

    @jakarta.json.bind.annotation.JsonbVisibility(AllVisible.class)
    public static class VisibleFields {
        public String name = "n";
        private String token = "tok";
        @JsonbTransient public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        String token() { return token; }
    }

    @jakarta.json.bind.annotation.JsonbVisibility(AllVisible.class)
    public static class VisibleFieldsSub extends TokenBase {
        @Override public String getToken() { return "sub-token"; }
    }

    public static class PublicFieldTransientGetter {
        public String token = "tok";
        @JsonbTransient public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
    }

    @Test
    void a_transient_getter_hides_the_setter_applied_after_a_creator() {
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"role\":\"admin\"}", CreatedAccount.class).role());
    }

    @Test
    void a_transient_field_hides_the_setter_applied_after_a_creator() {
        assertNull(jsonb.fromJson("{\"name\":\"n\",\"role\":\"admin\"}", CreatedWithTransientField.class).role());
    }

    @Test
    void a_visibility_strategy_does_not_read_the_field_of_a_transient_getter() {
        assertEquals("{\"name\":\"n\"}", jsonb.toJson(new VisibleFields()));
        assertEquals("tok", jsonb.fromJson("{\"name\":\"n\",\"token\":\"evil\"}", VisibleFields.class).token());
        assertEquals("base-token",
                jsonb.fromJson("{\"name\":\"n\",\"token\":\"evil\"}", VisibleFieldsSub.class).token());
    }

    @Test
    void a_public_field_is_not_read_when_its_getter_is_transient() {
        assertEquals("{}", jsonb.toJson(new PublicFieldTransientGetter()));
        assertEquals("tok", jsonb.fromJson("{\"token\":\"evil\"}", PublicFieldTransientGetter.class).token);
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
