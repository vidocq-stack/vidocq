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
package io.vidocq.champollion.jsonp.internal;

import jakarta.json.Json;
import jakarta.json.JsonNumber;
import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-20261203-18: bounds on the length of a number literal and on the scale of a number turned into a BigInteger. */
class NumberLimitsTest {

    private static final String LENGTH = "io.vidocq.champollion.jsonp.maxNumberLength";
    private static final String SCALE = "io.vidocq.champollion.jsonp.maxBigIntegerScale";

    private static String digits(int n) {
        return "7".repeat(n);
    }

    /** The first event of each way to parse {@code json}: String mode, Reader, InputStream. */
    private static void forEachSource(String json, java.util.function.Consumer<JsonParser> check) {
        check.accept(new ChampollionJsonParser(json));
        check.accept(Json.createParser(new StringReader(json)));
        check.accept(Json.createParser(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-", "1.", "1e"})
    void aNumberOfTheMaximumLengthIsRead(String head) {
        String literal = head + digits(1000 - head.length());
        forEachSource(literal, p -> {
            p.next();
            assertEquals(literal, p.getString());
        });
        // After other content, so that the literal crosses a refill of the Reader buffer.
        forEachSource("[\"" + "a".repeat(500) + "\"," + literal + "]", p -> {
            p.next();
            p.next();
            p.next();
            assertEquals(literal, p.getString());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-", "1.", "1e"})
    void aLongerNumberIsRejected(String head) {
        String literal = head + digits(1001 - head.length());
        forEachSource(literal, p -> assertThrows(JsonParsingException.class, p::next));
        forEachSource("[\"" + "a".repeat(500) + "\"," + literal + "]", p -> {
            p.next();
            p.next();
            assertThrows(JsonParsingException.class, p::next);
        });
    }

    @Test
    void aLongNumberInTheObjectModelIsRejected() {
        String json = "{\"a\":" + digits(1001) + "}";
        var reader = Json.createReader(new StringReader(json));
        assertThrows(JsonParsingException.class, reader::readObject);
        var parser = Json.createParser(new StringReader(json));
        parser.next();
        assertThrows(JsonParsingException.class, parser::getObject);
    }

    @Test
    void theErrorOfALongInvalidNumberDoesNotRepeatIt() {
        String literal = "1" + ".1".repeat(50_000);
        forEachSource(literal, p -> {
            var e = assertThrows(JsonParsingException.class, p::next);
            // At most a literal of the maximum length is quoted, with the location.
            assertTrue(e.getMessage().length() < 1200, () -> "message of " + e.getMessage().length() + " characters");
        });
    }

    @Test
    void aParserFactoryRaisesOrLowersTheLength() {
        var raised = Json.createParserFactory(Map.of(LENGTH, 2000));
        assertEquals(2000, raised.getConfigInUse().get(LENGTH));
        var p = raised.createParser(new StringReader(digits(2000)));
        p.next();
        assertEquals(new BigDecimal(digits(2000)), p.getBigDecimal());
        var lowered = Json.createParserFactory(Map.of(LENGTH, "10"));
        // Short literals, read on the fast path of the buffer.
        var q = lowered.createParser(new StringReader("[" + digits(11) + "]"));
        q.next();
        assertThrows(JsonParsingException.class, q::next);
        var bytes = lowered.createParser(new ByteArrayInputStream(digits(11).getBytes(StandardCharsets.UTF_8)));
        assertThrows(JsonParsingException.class, bytes::next);
    }

    @Test
    void aReaderFactoryRaisesTheLength() {
        var factory = Json.createReaderFactory(Map.of(LENGTH, 2000));
        var array = factory.createReader(new StringReader("[" + digits(1500) + "]")).readArray();
        assertEquals(new BigDecimal(digits(1500)), array.getJsonNumber(0).bigDecimalValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "many"})
    void aFactoryRefusesALengthThatIsNoPositiveInteger(String value) {
        Map<String, String> config = Map.of(LENGTH, value);
        assertThrows(IllegalArgumentException.class, () -> Json.createParserFactory(config));
        assertThrows(IllegalArgumentException.class, () -> Json.createReaderFactory(config));
    }

    @Test
    void aSystemPropertyRaisesTheLength() {
        withProperty(LENGTH, "1500", () -> {
            forEachSource(digits(1500), p -> p.next());
            forEachSource(digits(1501), p -> assertThrows(JsonParsingException.class, p::next));
            return null;
        });
    }

    private static JsonNumber parsed(String literal) {
        var p = new ChampollionJsonParser("[" + literal + "]");
        p.next();
        p.next();
        return (JsonNumber) p.getValue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e1001", "1e99999", "1e10000000", "-1e1001", "0e1001"})
    void aNumberOfAHugeScaleIsNotTurnedIntoABigInteger(String literal) {
        JsonNumber number = parsed(literal);
        assertThrows(ArithmeticException.class, number::bigIntegerValue);
        assertThrows(ArithmeticException.class, number::bigIntegerValueExact);
        JsonNumber built = Json.createValue(new BigDecimal(literal));
        assertThrows(ArithmeticException.class, built::bigIntegerValue);
    }

    /** A number below one has no integer part: nothing to expand for the conversion that drops the fraction. */
    @ParameterizedTest
    @ValueSource(strings = {"1e-1001", "-1e-200000", "123e-200000", "1e-1000000000", "0e-200000"})
    void aNumberBelowOneOfAHugeScaleIsZeroAsABigInteger(String literal) {
        assertEquals(BigInteger.ZERO, parsed(literal).bigIntegerValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e-1001", "-1e-200000", "1e-1000000000", "5e-1"})
    void aFractionIsNotAnExactBigInteger(String literal) {
        JsonNumber number = parsed(literal);
        assertThrows(ArithmeticException.class, number::bigIntegerValueExact);
    }

    /** A fraction with an integer part is still divided out, hence bounded. */
    @Test
    void aLongFractionWithAnIntegerPartKeepsTheScaleLimit() {
        JsonNumber number = Json.createValue(new BigDecimal(BigInteger.TEN.pow(1500), 1001));
        assertThrows(ArithmeticException.class, number::bigIntegerValue);
    }

    @Test
    void aNumberOfTheMaximumScaleIsTurnedIntoABigInteger() {
        assertEquals(BigInteger.TEN.pow(1000), parsed("1e1000").bigIntegerValueExact());
        assertEquals(BigInteger.ZERO, parsed("1e-1000").bigIntegerValue());
    }

    @Test
    void aSystemPropertyRaisesTheScale() {
        withProperty(SCALE, "1001", () -> {
            assertEquals(BigInteger.TEN.pow(1001), parsed("1e1001").bigIntegerValueExact());
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "many"})
    void anInvalidSystemPropertyLeavesTheDefault(String value) {
        withProperty(SCALE, value, () -> {
            JsonNumber beyond = parsed("1e1001");
            assertThrows(ArithmeticException.class, beyond::bigIntegerValue);
            return null;
        });
        withProperty(LENGTH, value, () -> {
            forEachSource(digits(1000), JsonParser::next);
            forEachSource(digits(1001), p -> assertThrows(JsonParsingException.class, p::next));
            return null;
        });
    }

    /** The accessors the JDK already bounds: they answer for any exponent. */
    @Test
    void theOtherAccessorsAcceptAHugeExponent() {
        JsonNumber huge = parsed("1e1000000000");
        assertEquals(0, huge.intValue());
        assertEquals(0L, huge.longValue());
        assertEquals(Double.POSITIVE_INFINITY, huge.doubleValue());
        assertThrows(ArithmeticException.class, huge::intValueExact);
        assertThrows(ArithmeticException.class, huge::longValueExact);
    }

    private static void withProperty(String name, String value, Supplier<Object> action) {
        String before = System.getProperty(name);
        System.setProperty(name, value);
        try {
            action.get();
        } finally {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        }
    }
}
