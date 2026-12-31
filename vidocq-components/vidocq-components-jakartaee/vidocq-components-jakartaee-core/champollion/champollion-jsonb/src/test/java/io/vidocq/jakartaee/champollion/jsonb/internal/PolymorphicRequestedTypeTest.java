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
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The class a {@code @JsonbTypeInfo} alias names must be one the requested type accepts: a payload never turns a
 * {@code Dog} into a {@code Cat}. The root of the hierarchy accepts every subtype it lists; an intermediate type, an
 * interface or a leaf only the subtypes assignable to it (BUG-20261212-35).
 */
@DisplayName("JSON-B — a @JsonbTypeInfo alias must name a subtype of the requested type")
class PolymorphicRequestedTypeTest {

    @JsonbTypeInfo(key = "@t", value = {
            @JsonbSubtype(alias = "dog", type = Dog.class),
            @JsonbSubtype(alias = "cat", type = Cat.class),
            @JsonbSubtype(alias = "bird", type = Bird.class)
    })
    public abstract static class Animal {
        public String name;
    }

    /** An intermediate type, without a {@code @JsonbTypeInfo} of its own. */
    public abstract static class Mammal extends Animal {}

    public static class Dog extends Mammal {}

    public static class Cat extends Mammal {}

    public static class Bird extends Animal {}

    @JsonbTypeInfo(key = "@k", value = {
            @JsonbSubtype(alias = "circle", type = Circle.class),
            @JsonbSubtype(alias = "square", type = Square.class)
    })
    public interface Shape {}

    /** An interface below the root, which only {@code Circle} implements. */
    public interface Round extends Shape {}

    public record Circle(double r) implements Round {}

    public record Square(double side) implements Shape {}

    /** A member typed with a leaf class. */
    public record Kennel(Dog dog) {}

    private final Jsonb jsonb = JsonbBuilder.create();

    @Test
    @DisplayName("a leaf class refuses the alias of a sibling")
    void aLeafRefusesTheAliasOfASibling() {
        JsonbException e = assertThrows(JsonbException.class,
                () -> jsonb.fromJson("{\"@t\":\"cat\",\"name\":\"Tom\"}", Dog.class));
        assertTrue(e.getMessage().contains(Cat.class.getName()), e.getMessage());
        assertTrue(e.getMessage().contains(Dog.class.getName()), e.getMessage());
    }

    @Test
    @DisplayName("a leaf class reads its own alias")
    void aLeafReadsItsOwnAlias() {
        Dog d = jsonb.fromJson("{\"@t\":\"dog\",\"name\":\"Rex\"}", Dog.class);
        assertEquals("Rex", d.name);
    }

    @Test
    @DisplayName("an intermediate class reads the subtypes below it and refuses the others")
    void anIntermediateTypeAcceptsOnlyItsSubtypes() {
        assertInstanceOf(Cat.class, jsonb.fromJson("{\"@t\":\"cat\",\"name\":\"Tom\"}", Mammal.class));
        assertInstanceOf(Dog.class, jsonb.fromJson("{\"@t\":\"dog\",\"name\":\"Rex\"}", Mammal.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"@t\":\"bird\",\"name\":\"Tweety\"}", Mammal.class));
    }

    @Test
    @DisplayName("the root reads every subtype it lists, as before")
    void theRootReadsEverySubtype() {
        assertInstanceOf(Dog.class, jsonb.fromJson("{\"@t\":\"dog\"}", Animal.class));
        assertInstanceOf(Cat.class, jsonb.fromJson("{\"@t\":\"cat\"}", Animal.class));
        assertInstanceOf(Bird.class, jsonb.fromJson("{\"@t\":\"bird\"}", Animal.class));
    }

    @Test
    @DisplayName("a record subtype refuses the alias of a sibling record")
    void aRecordRefusesTheAliasOfASibling() {
        assertEquals(new Circle(2), jsonb.fromJson("{\"@k\":\"circle\",\"r\":2}", Circle.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"@k\":\"square\",\"side\":2}", Circle.class));
        assertInstanceOf(Square.class, jsonb.fromJson("{\"@k\":\"square\",\"side\":2}", Shape.class));
    }

    @Test
    @DisplayName("an interface below the root accepts only the subtypes that implement it")
    void anIntermediateInterfaceAcceptsOnlyItsImplementations() {
        assertInstanceOf(Circle.class, jsonb.fromJson("{\"@k\":\"circle\",\"r\":1}", Round.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"@k\":\"square\",\"side\":1}", Round.class));
    }

    @Test
    @DisplayName("the class given as a Type and the element type of a container are checked too")
    void aTypeTargetAndAContainerElementAreChecked() {
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"@t\":\"cat\"}", (Type) Dog.class));
        Type dogs = TypeTokens.parameterized(List.class, Dog.class);
        assertThrows(JsonbException.class, () -> jsonb.fromJson("[{\"@t\":\"dog\"},{\"@t\":\"cat\"}]", dogs));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("[{\"@t\":\"cat\"}]", Dog[].class));
        Type byName = TypeTokens.parameterized(Map.class, String.class, Circle.class);
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"a\":{\"@k\":\"square\",\"side\":1}}", byName));
        assertInstanceOf(Dog.class, jsonb.fromJson("{\"dog\":{\"@t\":\"dog\"}}", Kennel.class).dog());
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"dog\":{\"@t\":\"cat\"}}", Kennel.class));
    }
}
