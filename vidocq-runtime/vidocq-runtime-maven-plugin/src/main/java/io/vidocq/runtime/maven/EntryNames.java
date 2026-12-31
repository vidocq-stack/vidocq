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
package io.vidocq.runtime.maven;

import io.vidocq.jakartaee.vauban.maven.module.JavaNames;

/**
 * The entry names of a dependency jar, turned into package names and quoted in the build log.
 *
 * <p>A zip entry name accepts anything: a line break, ESC, a C1 control, a bidirectional override, a dot inside a
 * directory name. Such a directory names no package the module system can load a class from, and its name, quoted
 * as the jar wrote it, could write lines of its own into the build log or drive the terminal that shows it.
 */
final class EntryNames {

    /** The code points of a quoted name kept before it is cut. */
    static final int MAX_QUOTED = 200;

    private EntryNames() {}

    /**
     * The package the directory {@code a/b} of a jar names, {@code a.b}, or {@code null} when it names none. Each
     * segment is checked before the slashes become dots: a segment holding a dot ({@code com/acme.v2}) would read as
     * a package the jar's classes are not in. The rule is {@link JavaNames#isQualifiedName}, the one
     * {@code vauban:modularize} applies to the same directories.
     */
    static String packageOfDirectory(String directory) {
        if (directory.indexOf('.') >= 0) {
            return null;
        }
        String pkg = directory.replace('/', '.');
        return JavaNames.isQualifiedName(pkg) ? pkg : null;
    }

    /**
     * {@code value} made safe for one line of the build log or of an exception message, read code point by code
     * point. Each control, format character (the bidirectional overrides and the supplementary tag characters among
     * them), line or paragraph separator, private-use or unassigned code point and unpaired surrogate is written as
     * the Java source escapes of its UTF-16 units: a backslash, {@code u} and four hexadecimal digits each, so a
     * supplementary one takes two ({@code U+E0001} is written as the escapes of {@code DB40} and {@code DC01})
     * and the form reads back unchanged. A backslash is doubled, so every escape in the output comes from here.
     * Other characters, legal supplementary ones included, stay readable. The text is cut after
     * {@value #MAX_QUOTED} code points, never inside a surrogate pair, and the rest counted in code points.
     */
    static String quote(Object value) {
        String s = String.valueOf(value);
        StringBuilder out = new StringBuilder(Math.min(s.length(), MAX_QUOTED) + 16);
        int i = 0;
        int kept = 0;
        while (i < s.length() && kept < MAX_QUOTED) {
            int codePoint = s.codePointAt(i);
            appendQuoted(out, codePoint);
            i += Character.charCount(codePoint);
            kept++;
        }
        if (i < s.length()) {
            out.append("... (").append(s.codePointCount(i, s.length())).append(" more characters)");
        }
        return out.toString();
    }

    private static void appendQuoted(StringBuilder out, int codePoint) {
        if (codePoint == '\\') {
            out.append("\\\\");
        } else if (isUnsafe(codePoint)) {
            for (char unit : Character.toChars(codePoint)) {
                out.append(String.format("\\u%04x", (int) unit));
            }
        } else {
            out.appendCodePoint(codePoint);
        }
    }

    private static boolean isUnsafe(int codePoint) {
        return switch (Character.getType(codePoint)) {
            case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                 Character.PRIVATE_USE, Character.UNASSIGNED, Character.SURROGATE -> true;
            default -> false;
        };
    }
}
