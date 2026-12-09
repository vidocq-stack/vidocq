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
 * The {@code $shape} of a replay, in the page's pure half: which field a string argument takes for the value a
 * replay fills, a choice, a number or a text with a hint, from a shape a panel wrote.
 */
class ReplayShapeCoreTest {

    private static PageCore core;

    @BeforeAll
    static void loadTheModule() {
        core = new PageCore();
    }

    @AfterAll
    static void closeTheEngine() {
        core.close();
    }

    /** The field {@code shape} (JSON) gives a value {@code current}, as JSON. */
    private static String field(String shape, String current) {
        return core.json(core.run("valueField", core.parse(shape), current));
    }

    @Test
    void aBooleanIsAChoiceOfTrueAndFalse() {
        assertEquals("{\"kind\":\"choice\",\"options\":[\"true\",\"false\"]}", field("{\"type\":\"boolean\"}", "true"));
    }

    @Test
    void aValueTheChoiceDoesNotHoldIsKeptAsAnOption() {
        assertEquals("{\"kind\":\"choice\",\"options\":[\"true\",\"false\",\"yes\"]}",
                field("{\"type\":\"boolean\"}", "yes"));
    }

    /**
     * A masked secret, or an empty value, is no option either: the list starts empty for the user to choose, and
     * never offers the mask; a number field takes it empty.
     */
    @Test
    void aMaskedOrEmptyValueLeavesTheChoiceToTheUser() {
        assertEquals("{\"kind\":\"choice\",\"options\":[\"\",\"true\",\"false\"]}",
                field("{\"type\":\"boolean\"}", "***"));
        assertEquals("{\"kind\":\"choice\",\"options\":[\"\",\"INFO\",\"WARNING\"]}",
                field("{\"enum\":[\"INFO\",\"WARNING\"]}", ""));
        assertEquals("{\"kind\":\"number\",\"step\":\"1\"}", field("{\"type\":\"integer\"}", "***"));
    }

    /**
     * The field a replay gives a string argument: none for one with allowed values, which keeps its list; the shape's
     * field otherwise, and a plain text without a shape, so that a field a former replay turned into a list or a
     * number is a text again.
     */
    @Test
    void aReplayWithoutAShapeGivesBackAPlainText() {
        assertEquals("null", core.json(core.run("replayField", true, core.parse("{\"value\":{\"type\":\"boolean\"}}"),
                "value", "true")));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}",
                core.json(core.run("replayField", false, core.parse("null"), "value", "Hello")));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}",
                core.json(core.run("replayField", false, core.parse("{\"key\":{\"type\":\"boolean\"}}"), "value",
                        "Hello")));
        assertEquals("{\"kind\":\"choice\",\"options\":[\"true\",\"false\"]}",
                core.json(core.run("replayField", false, core.parse("{\"value\":{\"type\":\"boolean\"}}"),
                        "value", "true")));
    }

    @Test
    void allowedValuesAreAChoiceOfThem() {
        assertEquals("{\"kind\":\"choice\",\"options\":[\"INFO\",\"WARNING\"]}",
                field("{\"enum\":[\"INFO\",\"WARNING\",5]}", "INFO"), "a value that is no string is left out");
    }

    @Test
    void anIntegerOrANumberIsANumberField() {
        assertEquals("{\"kind\":\"number\",\"step\":\"1\"}", field("{\"type\":\"integer\"}", "8080"));
        assertEquals("{\"kind\":\"number\",\"step\":\"any\"}", field("{\"type\":\"number\"}", "0.5"));
    }

    @Test
    void aNumberFieldThatCannotHoldTheValueIsAText() {
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}", field("{\"type\":\"integer\"}", "${PORT}"));
    }

    @Test
    void aStringWithADescriptionIsATextWithItAsHint() {
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"a duration, such as PT30S\"}",
                field("{\"type\":\"string\",\"description\":\"a duration, such as PT30S\"}", "PT1S"));
    }

    @Test
    void noShapeOrAnUnknownOneIsAText() {
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}", field("null", "x"));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}", field("{\"type\":\"object\"}", "x"));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}", field("[1]", "x"));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\"}", field("{\"enum\":[]}", "x"));
    }
}
