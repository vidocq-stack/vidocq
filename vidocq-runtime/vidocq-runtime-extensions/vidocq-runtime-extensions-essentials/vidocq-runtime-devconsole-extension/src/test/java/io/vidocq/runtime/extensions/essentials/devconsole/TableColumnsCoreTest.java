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
package io.vidocq.runtime.extensions.essentials.devconsole;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which columns of a sample's table the page aligns to the right, in the page's pure half: a column of numbers, every
 * cell of it, never a number alone in a column of text, which a wide column would push out of sight.
 */
class TableColumnsCoreTest {

    private static PageCore core;

    @BeforeAll
    static void loadTheModule() {
        core = new PageCore();
    }

    @AfterAll
    static void closeTheEngine() {
        core.close();
    }

    /** The columns {@code rows} (JSON) align to the right, as JSON. */
    private static String numeric(String rows) {
        return core.json(core.run("numericColumns", core.parse(rows)));
    }

    @Test
    void aColumnOfNumbersIsNumeric() {
        assertEquals("[false,true]", numeric("[[\"a\",\"105\"],[\"b\",\"400\"]]"));
    }

    @Test
    void aNumberInAColumnOfTextIsNot() {
        assertEquals("[false,false]", numeric("[[\"greeting.count\",\"3\"],[\"vidocq.app.path\",\"/Users/x/app\"]]"));
    }

    @Test
    void anEmptyCellLeavesItsColumnNumeric() {
        assertEquals("[true]", numeric("[[\"1\"],[\"\"],[\"12\"]]"));
    }

    @Test
    void aColumnOfEmptyCellsIsNot() {
        assertEquals("[false]", numeric("[[\"\"],[\"\"]]"));
    }

    @Test
    void rowsOfDifferentLengthsCountEachColumnTheyHave() {
        assertEquals("[true,false]", numeric("[[\"1\",\"x\"],[\"2\"]]"));
    }

    @Test
    void noRowsNoColumns() {
        assertEquals("[]", numeric("[]"));
    }
}
