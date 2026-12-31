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
package io.vidocq.jakartaee.champollion.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import jakarta.json.JsonException;
import jakarta.json.stream.JsonParser;

/** What a parser reports: its events with their text, and the refusal that ends them if the document has one. */
final class Events {

    private Events() {}

    static List<String> of(Supplier<JsonParser> source) {
        var seen = new ArrayList<String>();
        try (var parser = source.get()) {
            while (parser.hasNext()) {
                var event = parser.next();
                seen.add(switch (event) {
                    case KEY_NAME, VALUE_STRING, VALUE_NUMBER -> event + " " + parser.getString();
                    default -> event.name();
                });
            }
        } catch (JsonException e) {
            // the documented refusal of a document, a JsonParsingException included
            seen.add("refused " + e.getClass().getSimpleName());
        }
        return seen;
    }
}
