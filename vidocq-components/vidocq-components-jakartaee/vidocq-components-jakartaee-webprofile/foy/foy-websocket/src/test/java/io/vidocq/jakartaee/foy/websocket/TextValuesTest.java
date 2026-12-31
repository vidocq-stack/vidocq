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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.websocket.DecodeException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The primitives and their boxed classes built from a message or a path parameter. */
class TextValuesTest {

    private static final Map<Class<?>, Object> SEVEN = new LinkedHashMap<>();

    static {
        SEVEN.put(char.class, '7');
        SEVEN.put(byte.class, (byte) 7);
        SEVEN.put(short.class, (short) 7);
        SEVEN.put(int.class, 7);
        SEVEN.put(long.class, 7L);
        SEVEN.put(float.class, 7f);
        SEVEN.put(double.class, 7d);
        SEVEN.put(boolean.class, false);
    }

    @Test
    void aPrimitiveAndItsBoxedClassGiveTheSameValue() throws Exception {
        for (var expected : SEVEN.entrySet()) {
            Class<?> boxed = expected.getValue().getClass();

            assertTrue(TextValues.isBuiltFromText(expected.getKey()) && TextValues.isBuiltFromText(boxed));
            assertEquals(boxed, TextValues.boxed(expected.getKey()));
            assertEquals(expected.getValue(), TextValues.of(expected.getKey(), "7", "it"));
            assertEquals(expected.getValue(), TextValues.of(boxed, "7", "it"));
        }
        assertEquals(true, TextValues.of(boolean.class, "true", "it"));
    }

    @Test
    void anotherTypeIsNotBuilt() {
        assertFalse(TextValues.isBuiltFromText(String.class));
        assertEquals(String.class, TextValues.boxed(String.class));
    }

    /** As the other implementations do; the TCK sends "Echar" to a method that takes a char. */
    @Test
    void aCharacterIsTheFirstOneOfTheText() throws DecodeException {
        assertEquals('E', TextValues.of(char.class, "Echar", "the message"));
        assertEquals('E', TextValues.of(Character.class, "E", "the message"));
        assertThrows(DecodeException.class, () -> TextValues.of(char.class, "", "the message"));
    }

    @Test
    void aTextThatIsNoSuchValueIsRefusedWithoutBeingQuoted() {
        for (Class<?> type : List.of(byte.class, short.class, int.class, long.class, float.class,
                double.class)) {
            var refused = assertThrows(DecodeException.class, () -> TextValues.of(type, "secret", "the message"));

            assertEquals("the message is not a value of the type " + type, refused.getMessage());
            assertEquals("secret", refused.getText());
            assertNull(refused.getCause(), "its message quotes the text");
        }
    }
}
