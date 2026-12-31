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
import jakarta.json.bind.annotation.JsonbDateFormat;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link JsonbConfig#withLocale} is the default locale of {@code @JsonbNumberFormat} and {@code @JsonbDateFormat}
 * (JSON-B 3.0 §4.8: "default locale can be customized globally"); the locale of an annotation wins over it.
 */
@DisplayName("JSON-B — the locale of the configuration (BUG-20261204-94)")
class JsonbConfigLocaleTest {

    private static final BigDecimal AMOUNT = new BigDecimal("1234.5");
    private static final LocalDate DAY = LocalDate.of(1822, 9, 27);

    public static class Bean {
        @JsonbNumberFormat("#,##0.00")
        public BigDecimal amount;
        private BigDecimal price;
        @JsonbNumberFormat(value = "#,##0.00", locale = "en-US")
        public BigDecimal usAmount;
        private LocalDate day;

        @JsonbNumberFormat("#,##0.00")
        public BigDecimal getPrice() { return price; }
        @JsonbNumberFormat("#,##0.00")
        public void setPrice(BigDecimal price) { this.price = price; }

        @JsonbDateFormat("d MMMM yyyy")
        public LocalDate getDay() { return day; }
        @JsonbDateFormat("d MMMM yyyy")
        public void setDay(LocalDate day) { this.day = day; }
    }

    public record Rec(@JsonbNumberFormat("#,##0.00") BigDecimal amount, @JsonbDateFormat("d MMMM yyyy") LocalDate day) {}

    public static class Created {
        final LocalDate day;

        @JsonbCreator
        public Created(@JsonbProperty("day") @JsonbDateFormat("d MMMM yyyy") LocalDate day) { this.day = day; }
    }

    public record Plain(LocalDate day) {}

    private static Jsonb french() {
        return JsonbBuilder.create(new JsonbConfig().withLocale(Locale.FRANCE));
    }

    @Test
    void aBean() throws Exception {
        var bean = new Bean();
        bean.amount = AMOUNT;
        bean.setPrice(AMOUNT);
        bean.usAmount = AMOUNT;
        bean.setDay(DAY);
        String json = "{\"amount\":\"1 234,50\",\"day\":\"27 septembre 1822\",\"price\":\"1 234,50\","
                + "\"usAmount\":\"1,234.50\"}";
        try (Jsonb jsonb = french()) {
            assertEquals(json, jsonb.toJson(bean));
            Bean read = jsonb.fromJson(json, Bean.class);
            assertEquals(AMOUNT, read.amount);
            assertEquals(AMOUNT, read.getPrice());
            assertEquals(AMOUNT, read.usAmount);
            assertEquals(DAY, read.getDay());
        }
    }

    @Test
    void aRecordAndACreatorParameter() throws Exception {
        String json = "{\"amount\":\"1 234,50\",\"day\":\"27 septembre 1822\"}";
        try (Jsonb jsonb = french()) {
            assertEquals(json, jsonb.toJson(new Rec(AMOUNT, DAY)));
            assertEquals(new Rec(AMOUNT, DAY), jsonb.fromJson(json, Rec.class));
            assertEquals(DAY, jsonb.fromJson("{\"day\":\"27 septembre 1822\"}", Created.class).day);
        }
    }

    @Test
    void theDateFormatOfTheConfiguration() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDateFormat("d MMMM yyyy", Locale.GERMANY))) {
            String json = "{\"day\":\"27 September 1822\"}";
            assertEquals(json, jsonb.toJson(new Plain(DAY)));
            assertEquals(new Plain(DAY), jsonb.fromJson(json, Plain.class));
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDateFormat("d MMMM yyyy", Locale.ITALY))) {
            String json = "{\"day\":\"27 settembre 1822\"}";
            assertEquals(json, jsonb.toJson(new Plain(DAY)));
            assertEquals(new Plain(DAY), jsonb.fromJson(json, Plain.class));
        }
    }

    @Test
    void withoutALocaleTheFormatsDoNotDependOnTheMachine() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String day = DAY.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ROOT));
            String json = "{\"amount\":\"1,234.50\",\"day\":\"" + day + "\"}";
            assertEquals(json, jsonb.toJson(new Rec(AMOUNT, DAY)));
            assertEquals(new Rec(AMOUNT, DAY), jsonb.fromJson(json, Rec.class));
        }
    }

    /**
     * A creator parameter reads its {@code @JsonbDateFormat} in the locale a field writes it with: {@link Locale#ROOT}
     * without a locale, not the locale of the machine (BUG-20261205-92).
     */
    @Test
    void withoutALocaleACreatorParameterDoesNotDependOnTheMachine() throws Exception {
        String day = DAY.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ROOT));
        Locale machine = Locale.getDefault();
        Locale.setDefault(Locale.FRANCE);
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals(DAY, jsonb.fromJson("{\"day\":\"" + day + "\"}", Created.class).day);
        } finally {
            Locale.setDefault(machine);
        }
    }
}
