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
package io.vidocq.jakartaee.champollion.protobuf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.vidocq.jakartaee.champollion.protobuf.wkt.Any;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * The parser of a class is looked up once, not at every call: a static parser asks for the parser of each embedded
 * message it reads (BUG-20261209-125).
 */
class ParserLookupTest {

    @ProtobufMessage
    public record Point(@ProtobufField(number = 1, type = FieldType.INT32) int x) {}

    @Test
    void the_parser_of_a_class_is_looked_up_once() throws IOException {
        Parser<Point> first = Protobuf.parser(Point.class);
        assertSame(first, Protobuf.parser(Point.class));
        assertSame(Protobuf.parser(Any.class), Protobuf.parser(Any.class));
        assertEquals(new Point(7), first.parseFrom(Protobuf.toByteArray(new Point(7))));
    }

    @Test
    void a_later_call_under_another_context_class_loader_gets_the_same_parser() {
        Parser<Point> first = Protobuf.parser(Point.class);
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        thread.setContextClassLoader(new ClassLoader(null) {});
        try {
            assertSame(first, Protobuf.parser(Point.class));
        } finally {
            thread.setContextClassLoader(context);
        }
    }
}
