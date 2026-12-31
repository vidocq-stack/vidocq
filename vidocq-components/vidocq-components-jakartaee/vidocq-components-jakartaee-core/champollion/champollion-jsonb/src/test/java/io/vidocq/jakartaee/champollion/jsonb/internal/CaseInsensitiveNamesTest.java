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
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.config.PropertyNamingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link PropertyNamingStrategy#CASE_INSENSITIVE}: names are written unchanged, and "a property in JSON with name
 * PropertyNAME will be mapped to field propertyName".
 */
@DisplayName("JSON-B — CASE_INSENSITIVE reads a name whatever its case (BUG-20261204-91)")
class CaseInsensitiveNamesTest {

    public record SignRecord(String firstSeenYear) {}

    public static class SignBean {
        private String firstSeenYear;
        @JsonbProperty("carved-on")
        public String support;

        public String getFirstSeenYear() { return firstSeenYear; }
        public void setFirstSeenYear(String firstSeenYear) { this.firstSeenYear = firstSeenYear; }
    }

    public static class Created {
        final String year;
        public String extraNote;

        @JsonbCreator
        public Created(@JsonbProperty("firstSeenYear") String year) { this.year = year; }
    }

    @JsonbTypeInfo(key = "kind", value = {
            @JsonbSubtype(alias = "bird", type = Bird.class), @JsonbSubtype(alias = "fish", type = Fish.class)})
    public interface Sign {}

    public static class Bird implements Sign {
        public String wingColour;
    }

    public record Fish(String finColour) implements Sign {}

    /** Two names that differ by their case only. */
    public static class Twins {
        public String id;
        @JsonbProperty("ID")
        public String identity;
    }

    private Jsonb jsonb;

    @BeforeEach
    void create() {
        jsonb = JsonbBuilder.create(
                new JsonbConfig().withPropertyNamingStrategy(PropertyNamingStrategy.CASE_INSENSITIVE));
    }

    @AfterEach
    void close() throws Exception {
        jsonb.close();
    }

    @Test
    void aRecord() {
        assertEquals("{\"firstSeenYear\":\"1822\"}", jsonb.toJson(new SignRecord("1822")));
        assertEquals("1822", jsonb.fromJson("{\"FIRSTSEENYEAR\":\"1822\"}", SignRecord.class).firstSeenYear());
    }

    @Test
    void aBeanAnnotatedNamesIncluded() {
        SignBean bean = jsonb.fromJson("{\"FirstSEENYear\":\"1822\",\"CARVED-ON\":\"stone\",\"x\":[1]}", SignBean.class);
        assertEquals("1822", bean.getFirstSeenYear());
        assertEquals("stone", bean.support);
    }

    @Test
    void aCreatorAndThePropertiesOutsideIt() {
        Created created = jsonb.fromJson("{\"FIRSTSEENYEAR\":\"1822\",\"EXTRANOTE\":\"n\"}", Created.class);
        assertEquals("1822", created.year);
        assertEquals("n", created.extraNote);
    }

    @Test
    void polymorphicTypes() {
        assertEquals("blue", ((Bird) jsonb.fromJson("{\"kind\":\"bird\",\"WINGCOLOUR\":\"blue\"}", Sign.class)).wingColour);
        assertEquals(new Fish("red"), jsonb.fromJson("{\"kind\":\"fish\",\"FINCOLOUR\":\"red\"}", Sign.class));
    }

    @Test
    void theExactNameWinsOverAnotherCase() {
        Twins twins = jsonb.fromJson("{\"id\":\"lower\",\"ID\":\"upper\"}", Twins.class);
        assertEquals("lower", twins.id);
        assertEquals("upper", twins.identity);
    }

    @Test
    void theDefaultConfigurationStaysCaseSensitive() throws Exception {
        try (Jsonb byDefault = JsonbBuilder.create()) {
            assertNull(byDefault.fromJson("{\"FIRSTSEENYEAR\":\"1822\"}", SignRecord.class).firstSeenYear());
        }
    }
}
