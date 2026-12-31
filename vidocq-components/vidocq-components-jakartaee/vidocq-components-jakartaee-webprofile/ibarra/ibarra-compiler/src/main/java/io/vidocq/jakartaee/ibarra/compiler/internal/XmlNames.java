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
package io.vidocq.jakartaee.ibarra.compiler.internal;

import io.vidocq.jakartaee.ibarra.compiler.PageParseException;
import io.vidocq.jakartaee.ibarra.compiler.SourceLocation;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The XML name check of {@code jsp:element}, shared by pages and tag files: a name known at translation is checked
 * there, a name computed at request time is checked by the generated {@link #CHECK_METHOD} before it is written.
 */
public final class XmlNames {
    private static final String NAME_REGEX = "[\\p{L}_][\\p{L}\\p{N}\\p{M}_.:-]*";
    private static final Pattern NAME = Pattern.compile(NAME_REGEX);

    /** The generated method that returns its argument when it is an XML name and throws otherwise. */
    public static final String CHECK_METHOD = "_jspxXmlName";

    /** The source of {@link #CHECK_METHOD}, a private static member of the generated class. */
    public static final String CHECK_METHOD_SOURCE = "private static String " + CHECK_METHOD
            + "(String value) { if (!value.matches(" + JavaSource.quote(NAME_REGEX)
            + ")) throw new IllegalArgumentException(\"Invalid XML name: \" + value); return value; }\n";

    private XmlNames() {
    }

    /** Whether {@code value} is an XML name that {@code jsp:element} may write as an element or attribute name. */
    public static boolean isName(String value) {
        return NAME.matcher(value).matches();
    }

    /**
     * Records the name of a {@code jsp:attribute} of a {@code jsp:element} in {@code names}, the names its element
     * already writes, and fails translation when it is not an XML name or when the element already writes it.
     */
    public static void addAttributeName(String name, Set<String> names, SourceLocation at) {
        if (!isName(name) || !names.add(name))
            throw new PageParseException(at, "Invalid or duplicate element attribute: " + name);
    }

    /** The Java expression that checks the {@code String} expression {@code expression} at request time. */
    public static String checked(String expression) {
        return CHECK_METHOD + "(" + expression + ")";
    }
}
