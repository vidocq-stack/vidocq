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
package io.vidocq.runtime.extensions.jakartaee.web.foy;

import io.vidocq.foy.internal.webxml.WebAppDescriptor.EnvEntryDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EnvEntriesTest {

    private static EnvEntryDef entry(String name, String type, String value) {
        return new EnvEntryDef(name, type, value);
    }

    @Test
    void convertsTheSupportedTypes() {
        assertEquals("something", EnvEntries.convert(entry("a", "java.lang.String", "something")));
        assertEquals(Boolean.TRUE, EnvEntries.convert(entry("a", "java.lang.Boolean", "true")));
        assertEquals(Boolean.FALSE, EnvEntries.convert(entry("a", "boolean", "FALSE")));
        assertEquals(Byte.valueOf((byte) 7), EnvEntries.convert(entry("a", "java.lang.Byte", "7")));
        assertEquals(Short.valueOf((short) 8), EnvEntries.convert(entry("a", "java.lang.Short", "8")));
        assertEquals(Integer.valueOf(9), EnvEntries.convert(entry("a", "java.lang.Integer", "9")));
        assertEquals(Long.valueOf(10L), EnvEntries.convert(entry("a", "long", "10")));
        assertEquals(Float.valueOf(1.5f), EnvEntries.convert(entry("a", "java.lang.Float", "1.5")));
        assertEquals(Double.valueOf(2.5d), EnvEntries.convert(entry("a", "java.lang.Double", "2.5")));
        assertEquals(Character.valueOf('x'), EnvEntries.convert(entry("a", "java.lang.Character", "x")));
    }

    @Test
    void rejectsABadNumberNamingTheEntry() {
        var bad = entry("port", "java.lang.Integer", "abc");
        var thrown = assertThrows(IllegalArgumentException.class, () -> EnvEntries.convert(bad));
        assertTrue(thrown.getMessage().contains("port"), thrown.getMessage());
    }

    @Test
    void rejectsABadBoolean() {
        var bad = entry("flag", "java.lang.Boolean", "yes");
        var thrown = assertThrows(IllegalArgumentException.class, () -> EnvEntries.convert(bad));
        assertTrue(thrown.getMessage().contains("flag"), thrown.getMessage());
    }

    @Test
    void rejectsABadCharacter() {
        var bad = entry("letter", "java.lang.Character", "xy");
        var thrown = assertThrows(IllegalArgumentException.class, () -> EnvEntries.convert(bad));
        assertTrue(thrown.getMessage().contains("letter"), thrown.getMessage());
    }

    @Test
    void rejectsAnUnsupportedType() {
        var bad = entry("when", "java.util.Date", "now");
        var thrown = assertThrows(IllegalArgumentException.class, () -> EnvEntries.convert(bad));
        assertTrue(thrown.getMessage().contains("java.util.Date"), thrown.getMessage());
    }

    @Test
    void lookupAnswersTheRegisteredValue() {
        Object container = new Object();
        EnvEntries.register(container, List.of(entry("StringValue", "java.lang.String", "something")));
        assertEquals(Optional.of("something"), EnvEntries.lookup(container, "StringValue"));
    }

    @Test
    void lookupIsEmptyForAnUnknownName() {
        Object container = new Object();
        EnvEntries.register(container, List.of(entry("StringValue", "java.lang.String", "something")));
        assertEquals(Optional.empty(), EnvEntries.lookup(container, "Other"));
    }

    @Test
    void lookupIsEmptyWithoutARegistration() {
        assertEquals(Optional.empty(), EnvEntries.lookup(new Object(), "StringValue"));
    }

    @Test
    void registrationsAreIsolatedPerContainer() {
        Object one = new Object();
        Object two = new Object();
        EnvEntries.register(one, List.of(entry("StringValue", "java.lang.String", "first")));
        EnvEntries.register(two, List.of(entry("StringValue", "java.lang.String", "second")));
        assertEquals(Optional.of("first"), EnvEntries.lookup(one, "StringValue"));
        assertEquals(Optional.of("second"), EnvEntries.lookup(two, "StringValue"));
    }

    @Test
    void registeringNothingRegistersNothing() {
        Object container = new Object();
        EnvEntries.register(container, List.of());
        assertEquals(Optional.empty(), EnvEntries.lookup(container, "StringValue"));
    }
}
