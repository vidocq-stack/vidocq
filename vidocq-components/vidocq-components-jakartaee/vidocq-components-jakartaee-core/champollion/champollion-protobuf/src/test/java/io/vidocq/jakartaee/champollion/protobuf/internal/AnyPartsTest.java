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
package io.vidocq.jakartaee.champollion.protobuf.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The parts of an {@code Any} read from JSON compare by the content of their payload (BUG-20261209-124). */
class AnyPartsTest {

    private static final String URL = "type.googleapis.com/google.protobuf.Any";

    @Test
    void parts_compare_by_the_content_of_their_payload() {
        var parts = new ProtobufJsonRuntime.AnyParts(URL, new byte[] {1, 2}, List.of("a/b"));
        var same = new ProtobufJsonRuntime.AnyParts(URL, new byte[] {1, 2}, List.of("a/b"));
        assertEquals(parts, same);
        assertEquals(parts.hashCode(), same.hashCode());
        assertNotEquals(parts, new ProtobufJsonRuntime.AnyParts(URL, new byte[] {1, 3}, List.of("a/b")));
        assertNotEquals(parts, new ProtobufJsonRuntime.AnyParts(URL, new byte[] {1, 2}, List.of()));
        assertNotEquals(parts, new ProtobufJsonRuntime.AnyParts("x/y", new byte[] {1, 2}, List.of("a/b")));
        assertTrue(parts.toString().contains("[1, 2]"), parts.toString());
    }
}
