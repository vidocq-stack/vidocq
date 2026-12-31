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
package io.vidocq.jakartaee.champollion.jsonp.internal;

/**
 * Bound on the nesting depth of a document a parser reads (BUG-20261206-109). The parser itself keeps a bit per open
 * container and never recurses, but much above it does, once per level: the object model ({@code getValue()},
 * {@code getObject()}, {@code getArray()}, and {@code toString()}, {@code equals()} or a writer on what a
 * {@code JsonReader} built), the JSON-B readers and writers and the bindings Champollion generates. A body of a few hundred kilobytes of brackets would overflow the stack of any of them; the parser refuses
 * to open a container beyond the limit with a {@code JsonParsingException} instead.
 *
 * <p>The default is 500 levels, half the thousand of Eclipse Parsson and of Jackson: at a thousand levels, the JSON-B
 * reader or writer of a record with an {@code Optional} component, or of a polymorphic type, overflowed a stack of one
 * megabyte, the default of a Linux x86_64 JVM, and a plain record used all but one percent of it. At 500, each shape
 * tested uses a little more than half of such a stack. The default is raised, or lowered, by the
 * system property {@link #MAX_NESTING_DEPTH}, read each time a parser starts a document. A system property that is no
 * positive integer is ignored and the default applies; the same value given as a property of a JSON-P factory is
 * refused with an {@code IllegalArgumentException}.</p>
 */
public final class NestingLimits {

    /**
     * The system property, and the property of a {@code JsonParserFactory} or {@code JsonReaderFactory}, that bounds
     * the number of objects and arrays a document may open one in the other.
     */
    public static final String MAX_NESTING_DEPTH = "io.vidocq.champollion.jsonp.maxNestingDepth";

    /** Default of {@link #MAX_NESTING_DEPTH}. */
    public static final int DEFAULT_MAX_NESTING_DEPTH = 500;

    private NestingLimits() {}

    /**
     * The deepest nesting accepted: the system property when it is a positive decimal integer, the default otherwise.
     * The property is read as a decimal number only, not with {@code Integer.getInteger}, which reads {@code 010} as
     * eight and {@code 0x10} as sixteen.
     */
    public static int maxNestingDepth() {
        String text = System.getProperty(MAX_NESTING_DEPTH);
        if (text == null) return DEFAULT_MAX_NESTING_DEPTH;
        try {
            int value = Integer.parseInt(text.strip());
            return value > 0 ? value : DEFAULT_MAX_NESTING_DEPTH;
        } catch (NumberFormatException _) {
            return DEFAULT_MAX_NESTING_DEPTH;
        }
    }
}
