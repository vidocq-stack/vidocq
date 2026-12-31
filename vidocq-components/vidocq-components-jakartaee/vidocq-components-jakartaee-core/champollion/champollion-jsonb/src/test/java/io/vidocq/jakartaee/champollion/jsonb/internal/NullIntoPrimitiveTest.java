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
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A JSON {@code null} read into a primitive is refused with a {@code JsonbException} naming the property, whether the
 * primitive is a record component, a constructor parameter, a setter's or a field's (BUG-20261216-04). A property
 * absent from the document keeps its default value, and a {@code null} read into a boxed type stays {@code null}.
 */
class NullIntoPrimitiveTest {

    private static final String REFUSAL = "null for the primitive property ";

    public record Primitives(int i, long l, short s, byte b, char c, boolean z, float f, double d,
                             @JsonbProperty("renamed") int r) {}

    public record Boxed(Integer i, Boolean z) {}

    public static class Setter {
        private int count;

        public int getCount() { return count; }

        public void setCount(int count) { this.count = count; }
    }

    public static class PublicField {
        public long total;
    }

    public static class Created {
        private final int size;
        public boolean flag;

        @JsonbCreator
        public Created(@JsonbProperty("size") int size) { this.size = size; }

        public int size() { return size; }
    }

    public static class Hidden {
        private double ratio = 1.0;

        public double ratio() { return ratio; }
    }

    /** Shows the fields, whatever their visibility, and no method. */
    public static final class FieldsOnly implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return true; }

        @Override public boolean isVisible(Method method) { return false; }
    }

    private static Jsonb jsonb;
    private static Jsonb fields;

    @BeforeAll
    static void create() {
        jsonb = JsonbBuilder.create();
        fields = JsonbBuilder.create(new JsonbConfig().withPropertyVisibilityStrategy(new FieldsOnly()));
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
        fields.close();
    }

    private static void assertRefused(Jsonb with, Class<?> type, String property) {
        String json = "{\"" + property + "\":null}";
        var e = assertThrows(JsonbException.class, () -> with.fromJson(json, type), json);
        assertEquals(REFUSAL + property, e.getMessage());
    }

    @Test
    void aRecordComponent() {
        for (String property : List.of("i", "l", "s", "b", "c", "z", "f", "d", "renamed")) {
            assertRefused(jsonb, Primitives.class, property);
        }
    }

    @Test
    void aRecordComponentAbsentKeepsItsDefault() {
        assertEquals(new Primitives(0, 0, (short) 0, (byte) 0, '\0', false, 0f, 0d, 0),
                jsonb.fromJson("{}", Primitives.class));
    }

    @Test
    void aBoxedComponentReadsNull() {
        assertEquals(new Boxed(null, null), jsonb.fromJson("{\"i\":null,\"z\":null}", Boxed.class));
    }

    @Test
    void aSetter() {
        assertRefused(jsonb, Setter.class, "count");
        assertEquals(0, jsonb.fromJson("{}", Setter.class).getCount());
    }

    @Test
    void aPublicField() {
        assertRefused(jsonb, PublicField.class, "total");
    }

    @Test
    void aCreatorParameterAndAPropertySetAfterIt() {
        assertRefused(jsonb, Created.class, "size");
        assertRefused(jsonb, Created.class, "flag");
        assertEquals(0, jsonb.fromJson("{}", Created.class).size());
    }

    @Test
    void aNonPublicFieldAVisibilityStrategyShows() {
        assertRefused(fields, Hidden.class, "ratio");
        assertEquals(1.0, fields.fromJson("{}", Hidden.class).ratio());
    }
}
