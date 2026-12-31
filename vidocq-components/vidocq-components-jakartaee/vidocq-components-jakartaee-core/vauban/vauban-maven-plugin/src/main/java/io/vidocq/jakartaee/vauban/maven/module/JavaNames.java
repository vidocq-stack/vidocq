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

import javax.lang.model.SourceVersion;

/**
 * The names a jar hands over — its directories, its service files, the lines of those files — checked before they
 * go into a module descriptor.
 *
 * <p>A zip entry name accepts anything, and {@link java.lang.module.ModuleDescriptor#read} reads back a descriptor
 * whose package or class names hold a line break or a control character without complaint: the check has to happen
 * where the descriptor is written.
 */
public final class JavaNames {

    private JavaNames() {}

    /**
     * Dot-separated Java identifiers, {@code $} included, as in a package name or a nested type's binary name. No
     * segment is empty, a keyword, {@code _}, or a boolean or null literal. The characters
     * {@link Character#isIdentifierIgnorable} names (most controls, ESC among them, and the Unicode format characters)
     * are refused, although {@link Character#isJavaIdentifierPart} accepts them: no source file names a type or a
     * package with one.
     */
    public static boolean isQualifiedName(String name) {
        for (String part : name.split("\\.", -1)) {
            if (!isIdentifier(part)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIdentifier(String part) {
        return !part.isEmpty() && Character.isJavaIdentifierStart(part.codePointAt(0))
                && part.codePoints().allMatch(JavaNames::isNamePart) && !SourceVersion.isKeyword(part);
    }

    private static boolean isNamePart(int codePoint) {
        return Character.isJavaIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint);
    }
}
