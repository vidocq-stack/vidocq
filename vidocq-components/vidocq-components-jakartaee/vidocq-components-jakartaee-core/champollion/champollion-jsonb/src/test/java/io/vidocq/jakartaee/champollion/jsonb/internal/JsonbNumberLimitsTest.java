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

import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf;
import jakarta.json.Json;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** BUG-20261203-18: JSON-B bounds the numbers it converts, from a JSON number or from a string. */
class JsonbNumberLimitsTest {

    public static class Holder {
        public BigInteger value;
        public List<BigInteger> values;
    }

    public static class Formatted {
        @JsonbNumberFormat("#0.##")
        public BigDecimal amount;
    }

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    /** Many short literals of a large exponent: each is cheap to send and costly to expand. */
    @Test
    void manyBigIntegersOfALargeExponentAreRejected() {
        String json = "{\"values\":[" + "1e99999,".repeat(19_999) + "1e99999]}";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Holder.class));
    }

    @Test
    void manyBigIntegersAtTheScaleLimitAreRead() {
        String json = "{\"values\":[" + "1e1000,".repeat(19_999) + "1e1000]}";
        assertEquals(20_000, jsonb.fromJson(json, Holder.class).values.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e1001", "1e10000000", "1e-10000000"})
    void aBigIntegerOfAHugeScaleIsRejected(String literal) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(literal, BigInteger.class));
        String member = "{\"value\":" + literal + "}";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(member, Holder.class));
        String element = "{\"values\":[" + literal + "]}";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(element, Holder.class));
    }

    @Test
    void theNativeCodecRejectsAHugeScale() {
        JsonParser parser = Json.createParser(new StringReader("[1e10000000]"));
        parser.next();
        JsonbLeaf leaf = JsonbLeaf.of(BigInteger.class);
        assertThrows(JsonbException.class, () -> leaf.read(parser));
    }

    @Test
    void aBigIntegerOfAModestExponentIsRead() {
        assertEquals(BigInteger.TEN.pow(30), jsonb.fromJson("1e30", BigInteger.class));
    }

    @Test
    void aLongNumberLiteralIsRejected() {
        String literal = "7".repeat(1001);
        assertThrows(RuntimeException.class, () -> jsonb.fromJson(literal, BigDecimal.class));
        assertThrows(RuntimeException.class, () -> jsonb.fromJson("{\"value\":" + literal + "}", Holder.class));
    }

    @Test
    void aLongStringReadAsANumberIsRejected() {
        String json = "\"" + "7".repeat(1001) + "\"";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Number.class));
        assertEquals(new BigDecimal("12"), jsonb.fromJson("\"12\"", Number.class));
    }

    @Test
    void aLongStringReadThroughANumberFormatIsRejected() {
        String json = "{\"amount\":\"" + "7".repeat(1001) + "\"}";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Formatted.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e1001", "1e10000000", "1e-10000000"})
    void aNumberFormatDoesNotExpandAHugeExponent(String literal) {
        Formatted formatted = new Formatted();
        formatted.amount = new BigDecimal(literal);
        assertThrows(JsonbException.class, () -> jsonb.toJson(formatted));
    }
}
