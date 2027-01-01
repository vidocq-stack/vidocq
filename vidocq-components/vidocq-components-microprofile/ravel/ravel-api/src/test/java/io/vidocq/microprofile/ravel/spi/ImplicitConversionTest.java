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
package io.vidocq.microprofile.ravel.spi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A generated implicit converter keeps the contract of Ravel's reflective one. */
class ImplicitConversionTest {

    enum Level { LOW, HIGH }

    @Test
    void convertsThroughTheFactory() {
        assertEquals(42, ImplicitConversion.of(Integer.class, Integer::valueOf).convert("42"));
    }

    @Test
    void anEmptyValueIsNullAndANullOneIsRefused() {
        var converter = ImplicitConversion.of(Integer.class, Integer::valueOf);
        assertNull(converter.convert(""));
        assertThrows(NullPointerException.class, () -> converter.convert(null));
    }

    @Test
    void anIllegalArgumentOrNullPointerOfTheFactoryIsNamedAndNotKept() {
        // a parsing factory's message quotes its input: Integer.valueOf("s3cr3t") says For input string: "s3cr3t"
        var rejecting = ImplicitConversion.of(Integer.class, Integer::valueOf);
        var thrown = assertThrows(IllegalArgumentException.class, () -> rejecting.convert("s3cr3t"));
        assertEquals("Cannot convert the value to java.lang.Integer: java.lang.NumberFormatException",
                thrown.getMessage());
        assertNull(thrown.getCause());
        var nulling = ImplicitConversion.of(String.class, v -> { throw new NullPointerException("s3cr3t"); });
        var npe = assertThrows(IllegalArgumentException.class, () -> nulling.convert("x"));
        assertEquals("Cannot convert the value to java.lang.String: java.lang.NullPointerException", npe.getMessage());
        assertNull(npe.getCause());
    }

    @Test
    void anyOtherFailureBecomesAnIllegalArgumentThatNamesTheTypeAndNotTheValue() {
        // the failure of a factory often quotes the text it could not read: it is named, not kept
        var failing = ImplicitConversion.of(String.class, v -> { throw new IllegalStateException("bad " + v); });
        var thrown = assertThrows(IllegalArgumentException.class, () -> failing.convert("s3cr3t"));
        assertEquals("Cannot convert the value to java.lang.String: java.lang.IllegalStateException",
                thrown.getMessage());
        assertNull(thrown.getCause());
    }

    @Test
    void enumsConvertByName() {
        var converter = ImplicitConversion.ofEnum(Level.class);
        assertEquals(Level.HIGH, converter.convert("HIGH"));
        assertNull(converter.convert(""));
        assertThrows(IllegalArgumentException.class, () -> converter.convert("MEDIUM"));
    }

    @Test
    void anUnknownEnumConstantNamesTheTypeAndNotTheValue() {
        var converter = ImplicitConversion.ofEnum(Level.class);
        var thrown = assertThrows(IllegalArgumentException.class, () -> converter.convert("s3cr3t"));
        assertEquals("Cannot convert the value to enum " + Level.class.getName(), thrown.getMessage());
        assertNull(thrown.getCause(), "Enum.valueOf's message quotes the value");
    }

    /** What the generated code throws for a checked exception of a factory: passed on as it is, once. */
    @Test
    void aRefusalOfTheGeneratedCodeIsPassedOnAsItIs() {
        var converter = ImplicitConversion.of(String.class, value -> {
            throw ImplicitConversion.refused("com.example.Money", new java.io.IOException("refused " + value));
        });
        var thrown = assertThrows(IllegalArgumentException.class, () -> converter.convert("s3cr3t"));
        assertEquals("Cannot convert the value to com.example.Money: java.io.IOException", thrown.getMessage());
        assertNull(thrown.getCause(), "the message of the failure may quote the value");
    }
}
