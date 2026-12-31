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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import jakarta.json.stream.JsonParsingException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A number that a read cuts in two is checked like one that stands whole in the buffer: the same events come before
 * the refusal of an invalid one (BUG-20261222-61).
 */
class NumberAcrossReadsTest {

    @ParameterizedTest
    @ValueSource(strings = {"[1-2]", "[15-2.e0]", "[1.5.3]", "[2e1+]", "1-", "{\"a\":-0-}", "[7E]"})
    void anInvalidNumberIsRefusedAlikeWhateverTheReads(String text) {
        var whole = events(new ChampollionJsonParser(new StringReader(text)));
        assertEquals(whole, events(new ChampollionJsonParser(oneCharacterAtATime(text))));
        assertEquals(whole, events(new ChampollionJsonParser(text)));
    }

    private static List<String> events(ChampollionJsonParser parser) {
        var seen = new ArrayList<String>();
        try (parser) {
            while (parser.hasNext()) {
                seen.add(parser.next().name());
            }
        } catch (JsonParsingException _) {
            seen.add("refused");
        }
        return seen;
    }

    private static Reader oneCharacterAtATime(String text) {
        return new FilterReader(new StringReader(text)) {
            @Override
            public int read(char[] target, int offset, int length) throws IOException {
                return super.read(target, offset, Math.min(length, 1));
            }
        };
    }
}
