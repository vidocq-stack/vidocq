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
import jakarta.json.bind.annotation.JsonbPropertyOrder;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.config.PropertyNamingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Parameter;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * JSON-B 3.0 §4.1.3: a {@link PropertyNamingStrategy} of the application translates the names both ways, wherever a
 * property gets its name.
 */
@DisplayName("JSON-B — a PropertyNamingStrategy object (BUG-20261204-90)")
class NamingStrategyObjectTest {

    private static final String YEAR = "1822";

    public record SignRecord(String firstSeenYear) {}

    @JsonbPropertyOrder({"firstSeenYear"})
    public static class SignBean {
        private String firstSeenYear;
        public String carvedOn;
        @JsonbProperty("keep")
        public String other;

        public String getFirstSeenYear() { return firstSeenYear; }
        public void setFirstSeenYear(String firstSeenYear) { this.firstSeenYear = firstSeenYear; }
    }

    /** Its parameter has no {@code @JsonbProperty}: its JSON name is the translated name of the parameter. */
    public static class Created {
        final String value;

        @JsonbCreator
        public Created(String firstSeenYear) { this.value = firstSeenYear; }
    }

    @JsonbTypeInfo(key = "kind", value = {@JsonbSubtype(alias = "bird", type = Bird.class)})
    public interface Sign {}

    public static class Bird implements Sign {
        private String wingColour;
        public int tailFeathers;

        public String getWingColour() { return wingColour; }
        public void setWingColour(String wingColour) { this.wingColour = wingColour; }
    }

    private Jsonb jsonb;

    @BeforeEach
    void create() {
        PropertyNamingStrategy upperCase = name -> name.toUpperCase(Locale.ROOT);
        jsonb = JsonbBuilder.create(new JsonbConfig().withPropertyNamingStrategy(upperCase));
    }

    @AfterEach
    void close() throws Exception {
        jsonb.close();
    }

    @Test
    void aRecord() {
        assertEquals("{\"FIRSTSEENYEAR\":\"1822\"}", jsonb.toJson(new SignRecord(YEAR)));
        assertEquals(new SignRecord(YEAR), jsonb.fromJson("{\"FIRSTSEENYEAR\":\"1822\"}", SignRecord.class));
    }

    @Test
    void aBeanWhoseAnnotatedNameIsKept() {
        var bean = new SignBean();
        bean.setFirstSeenYear(YEAR);
        bean.carvedOn = "stone";
        bean.other = "o";
        String json = "{\"FIRSTSEENYEAR\":\"1822\",\"CARVEDON\":\"stone\",\"keep\":\"o\"}";
        assertEquals(json, jsonb.toJson(bean));

        SignBean read = jsonb.fromJson(json, SignBean.class);
        assertEquals(YEAR, read.getFirstSeenYear());
        assertEquals("stone", read.carvedOn);
        assertEquals("o", read.other);
    }

    @Test
    void aCreatorParameterWithoutAName() throws Exception {
        Parameter parameter = Created.class.getConstructor(String.class).getParameters()[0];
        String json = "{\"" + parameter.getName().toUpperCase(Locale.ROOT) + "\":\"1822\"}";
        assertEquals(YEAR, jsonb.fromJson(json, Created.class).value);
    }

    @Test
    void aPolymorphicBean() {
        var bird = new Bird();
        bird.setWingColour("blue");
        bird.tailFeathers = 3;
        String json = "{\"kind\":\"bird\",\"TAILFEATHERS\":3,\"WINGCOLOUR\":\"blue\"}";
        assertEquals(json, jsonb.toJson(bird));

        Bird read = (Bird) jsonb.fromJson(json, Sign.class);
        assertEquals("blue", read.getWingColour());
        assertEquals(3, read.tailFeathers);
    }
}
