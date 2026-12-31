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
package io.vidocq.jakartaee.vauban.maven.module;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class JavaNamesTest {

    /** A Unicode format character, built from its code point so that no source line holds it. */
    private static final char RIGHT_TO_LEFT_OVERRIDE = (char) 0x202e;

    @Test
    void aQualifiedNameIsDotSeparatedJavaIdentifiers() {
        assertTrue(JavaNames.isQualifiedName("com.acme.Foo$Bar"));
        assertTrue(JavaNames.isQualifiedName("été.ça"));
        assertTrue(JavaNames.isQualifiedName("com.acme.record.var"), "a contextual keyword is a legal identifier");
        assertFalse(JavaNames.isQualifiedName(""));
        assertFalse(JavaNames.isQualifiedName(".com"));
        assertFalse(JavaNames.isQualifiedName("com."));
        assertFalse(JavaNames.isQualifiedName("com..acme"));
        assertFalse(JavaNames.isQualifiedName("com.9acme"));
        assertFalse(JavaNames.isQualifiedName("com.ac me"));
        assertFalse(JavaNames.isQualifiedName("com.module-info"));
        assertFalse(JavaNames.isQualifiedName("com/acme"));
        assertFalse(JavaNames.isQualifiedName("com.acme\nline"));
    }

    @Test
    void aKeywordOrLiteralIsNoSegmentOfAQualifiedName() {
        assertFalse(JavaNames.isQualifiedName("com.int"));
        assertFalse(JavaNames.isQualifiedName("class.acme"));
        assertFalse(JavaNames.isQualifiedName("com._"));
        assertFalse(JavaNames.isQualifiedName("com.true"));
        assertFalse(JavaNames.isQualifiedName("null"));
    }

    @Test
    void anIgnorableCharacterIsNoPartOfAQualifiedName() {
        // Character.isJavaIdentifierPart accepts ESC, DEL, the C1 controls and the format characters.
        assertFalse(JavaNames.isQualifiedName("com.a\u001bb"));
        assertFalse(JavaNames.isQualifiedName("com.a\u007fb"));
        assertFalse(JavaNames.isQualifiedName("com.a\u009bb"));
        assertFalse(JavaNames.isQualifiedName("com.a" + RIGHT_TO_LEFT_OVERRIDE + "b"));
    }
}
