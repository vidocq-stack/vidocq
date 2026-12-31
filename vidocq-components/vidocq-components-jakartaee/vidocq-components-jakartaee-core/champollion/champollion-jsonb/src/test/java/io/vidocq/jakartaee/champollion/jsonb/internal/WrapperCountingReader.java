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

import jakarta.json.stream.JsonParser;

import java.io.Reader;

/**
 * A JSON source that gives the parser one character per read and records, at each read, how many parser wrappers
 * stand between the reading code and Champollion's own parser: the stack frames of a {@link JsonParser} outside
 * {@code champollion-jsonp}. Every wrapper forwards every call, so that number is what each token costs on top of
 * the parsing, and it does not depend on the speed of the machine.
 */
final class WrapperCountingReader extends Reader {

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private final String json;
    private int position;
    private int mostWrappers;

    WrapperCountingReader(String json) {
        this.json = json;
    }

    /** The most wrappers seen on the stack of one read. */
    int mostWrappers() {
        return mostWrappers;
    }

    @Override
    public int read(char[] buffer, int offset, int length) {
        int wrappers = WALKER.walk(frames -> (int) frames.filter(WrapperCountingReader::isWrapper).count());
        mostWrappers = Math.max(mostWrappers, wrappers);
        if (position == json.length()) return -1;
        if (length == 0) return 0;
        buffer[offset] = json.charAt(position++);
        return 1;
    }

    private static boolean isWrapper(StackWalker.StackFrame frame) {
        Class<?> type = frame.getDeclaringClass();
        return JsonParser.class.isAssignableFrom(type)
                && !type.getPackageName().startsWith("io.vidocq.jakartaee.champollion.jsonp");
    }

    @Override
    public void close() {
        // a string holds nothing to release
    }
}
