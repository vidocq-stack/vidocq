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
        assertEquals("{\"kind\":\"choice\",\"options\":[\"INFO\",\"WARNING\"]}",
                field("{\"enum\":[\"INFO\",\"WARNING\"]}", ""), "an empty value is no option");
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
