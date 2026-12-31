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

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.StringReader;

import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.json.spi.JsonProvider;

import org.junit.jupiter.api.Test;

/** An array index past {@code int} is refused like any index out of bounds (BUG-20261222-62). */
class PointerIndexOverflowTest {

    private static final JsonProvider JSON = JsonProvider.provider();

    @Test
    void anIndexPastIntIsAJsonException() {
        JsonObject document;
        try (var reader = JSON.createReader(new StringReader("{\"a\":[1]}"))) {
            document = reader.readObject();
        }
        var pointer = JSON.createPointer("/a/99999999999");
        assertThrows(JsonException.class, () -> pointer.getValue(document));
        assertThrows(JsonException.class, () -> pointer.add(document, JsonValue.TRUE));
        assertThrows(JsonException.class, () -> pointer.replace(document, JsonValue.TRUE));
        assertThrows(JsonException.class, () -> pointer.remove(document));
    }
}
