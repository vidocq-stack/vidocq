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

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The edit column of a sample's table, in the page's pure half: which cell is an edit, the field it gives the value,
 * what its tick and its reset send, which row an open edit lives on after a poll, and which actions the panel's bar
 * leaves to the rows (dev-console-panels.adoc, "An edit column").
 */
class InlineEditCoreTest {

    private static final String COLUMNS = "[\"key\",\"value\",\"type\",\"edit\",\"status\"]";
    private static final String PORT = "override {\"key\":\"vidocq.http.port\",\"value\":\"8081\",\"$edit\":\"value\","
            + "\"$shape\":{\"value\":{\"type\":\"integer\"}},\"$undo\":\"reset\"}";
    private static final String SECRET = "override {\"key\":\"db.password\",\"value\":\"***\",\"$edit\":\"value\","
            + "\"$undo\":\"reset\",\"$changed\":true}";
    private static final String FLAG = "override {\"key\":\"app.on\",\"value\":\"true\",\"$edit\":\"value\","
            + "\"$shape\":{\"value\":{\"type\":\"boolean\"}}}";

    private static PageCore core;

    @BeforeAll
    static void loadTheModule() {
        core = new PageCore();
    }

    @AfterAll
    static void closeTheEngine() {
        core.close();
    }

    private static Value edit(String cell) {
        return core.run("readEdit", cell, core.parse(COLUMNS));
    }

    private static String json(Value value) {
        return core.json(value);
    }

    @Test
    void anEditCellNamesItsActionTheArgumentTheColumnAndTheType() {
        assertEquals("{\"action\":\"override\",\"argument\":\"value\",\"column\":1,\"value\":\"8081\","
                + "\"shape\":{\"type\":\"integer\"},\"arguments\":{\"key\":\"vidocq.http.port\"},\"undo\":\"reset\","
                + "\"changed\":false}", json(edit(PORT)));
        assertEquals("{\"action\":\"override\",\"argument\":\"value\",\"column\":1,\"value\":\"***\",\"shape\":null,"
                + "\"arguments\":{\"key\":\"db.password\"},\"undo\":\"reset\",\"changed\":true}", json(edit(SECRET)));
    }

    /** {@code $column} names the column whose cell turns into the field when it is not the argument's own name. */
    @Test
    void theColumnMayBeNamedApartFromTheArgument() {
        assertEquals(4, edit("set {\"name\":\"a\",\"to\":\"b\",\"$edit\":\"to\",\"$column\":\"status\"}")
                .getMember("column").asInt());
    }

    @Test
    void aCellThatIsNoEditIsNull() {
        for (String cell : new String[] {"", "Replay", "override", "override [1]", "Override {\"value\":\"x\",\"$edit\""
                + ":\"value\"}", "override {\"value\":\"x\"}", "override {\"value\":\"x\",\"$edit\":\"missing\"}",
                "override {\"value\":5,\"$edit\":\"value\"}",
                "override {\"key\":5,\"value\":\"x\",\"$edit\":\"value\"}",
                "override {\"x\":\"1\",\"$edit\":\"x\"}", "override {\"value\":\"x\",\"$edit\":\"value\",\"$column\":"
                + "\"edit\"}", "override {\"value\":\"x\",\"$edit\":\"value\",\"$column\":\"nowhere\"}",
                "override {not json"}) {
            assertEquals("null", json(edit(cell)), cell);
        }
        assertEquals("null", json(core.run("readEdit", core.parse("null"), core.parse(COLUMNS))));
    }

    /** The field follows the key's type as the replay's shape does; a masked value starts empty. */
    @Test
    void theFieldFollowsTheTypeAndAMaskedValueStartsEmpty() {
        assertEquals("{\"kind\":\"number\",\"step\":\"1\",\"value\":\"8081\"}",
                json(core.run("editField", edit(PORT))));
        assertEquals("{\"kind\":\"choice\",\"options\":[\"true\",\"false\"],\"value\":\"true\"}",
                json(core.run("editField", edit(FLAG))));
        assertEquals("{\"kind\":\"text\",\"placeholder\":\"\",\"value\":\"\"}",
                json(core.run("editField", edit(SECRET))));
    }

    /** The tick sends the edit's action with the cell's other arguments as they are and the edited one as typed. */
    @Test
    void theTickSendsTheCellsArgumentsWithTheTypedValue() {
        assertEquals("{\"key\":\"vidocq.http.port\",\"value\":\"9090\"}",
                json(core.run("editBody", edit(PORT), "9090")));
        assertEquals("{\"key\":\"db.password\",\"value\":\"\"}", json(core.run("editBody", edit(SECRET), "")));
    }

    /** The reset is offered on a changed row only, and sends the cell's arguments but the edited one. */
    @Test
    void theResetIsOfferedOnAChangedRowOnly() {
        assertEquals("{\"action\":\"reset\",\"body\":{\"key\":\"db.password\"}}",
                json(core.run("undoCall", edit(SECRET))));
        assertEquals("null", json(core.run("undoCall", edit(PORT))), "nothing to reset");
        assertEquals("null", json(core.run("undoCall", edit(FLAG))), "no reset action");
    }

    /** A poll rebuilds the table: an open edit finds its row again by what it sends, wherever the row moved. */
    @Test
    void anOpenEditFindsItsRowAgainAfterAPoll() {
        String identity = core.run("editIdentity", edit(PORT)).asString();
        String rows = "[[\"db.password\",\"***\",\"\",\"" + escaped(SECRET) + "\",\"\"],"
                + "[\"vidocq.http.port\",\"8082\",\"int\",\"" + escaped(PORT.replace("8081", "8082")) + "\",\"\"]]";

        assertEquals(1, core.run("keptEdit", identity, core.parse(COLUMNS), core.parse(rows)).asInt());
        assertEquals(-1, core.run("keptEdit", identity, core.parse(COLUMNS), core.parse("[]")).asInt(),
                "its row is gone: the edit closes");
        assertEquals(-1, core.run("keptEdit", identity, core.parse("[\"key\"]"), core.parse(rows)).asInt());
    }

    /** Enter applies, Escape cancels, any other key types. */
    @Test
    void enterAppliesAndEscapeCancels() {
        assertEquals("apply", core.run("editKey", "Enter").asString());
        assertEquals("cancel", core.run("editKey", "Escape").asString());
        assertEquals("null", json(core.run("editKey", "a")));
    }

    /** The actions a panel's rows reach: the bar folds those the rows edit with, and leaves out their resets. */
    @Test
    void theBarLeavesToTheRowsTheActionsTheyReach() {
        String sample = "{\"values\":[{\"key\":\"keys\",\"kind\":\"table\",\"columns\":" + COLUMNS
                + ",\"rows\":[[\"a\",\"1\",\"\",\"" + escaped(PORT) + "\",\"\"],[\"b\",\"\",\"\",\"\",\"\"]]},{\"key\":\"n\","
                + "\"kind\":\"text\"}],\"groups\":[{\"name\":\"g\",\"values\":[{\"key\":\"t\",\"kind\":\"table\","
                + "\"columns\":[\"x\",\"edit\"],\"rows\":[[\"1\",\"" + escaped("set {\"x\":\"1\",\"$edit\":\"x\","
                + "\"$undo\":\"clear\"}") + "\"]]}]}]}";

        assertEquals("{\"edits\":[\"override\",\"set\"],\"undos\":[\"clear\",\"reset\"]}",
                json(core.run("rowActions", core.parse(sample))));
        assertEquals("{\"edits\":[],\"undos\":[]}", json(core.run("rowActions", core.parse("null"))));
        assertEquals("{\"edits\":[],\"undos\":[]}", json(core.run("rowActions", core.parse("{\"error\":\"x\"}"))));
    }

    /** What an action's answer says, the same for a form and for a row's tick. */
    @Test
    void anAnswerReadsAsAnOutcome() {
        assertEquals("{\"state\":\"ok\",\"summary\":\"k = 1: the application reloads\",\"answered\":true}",
                json(core.run("actionOutcome", 200, core.parse("{\"result\":\"k = 1: the application reloads\"}"))));
        assertEquals("{\"state\":\"error\",\"summary\":\"not overridden: 'x' is not an int\",\"answered\":true}",
                json(core.run("actionOutcome", 200, core.parse("{\"result\":\"not overridden: 'x' is not an int\","
                        + "\"error\":true}"))));
        assertEquals("{\"state\":\"error\",\"summary\":\"failed: java.lang.IllegalStateException\",\"answered\":false}",
                json(core.run("actionOutcome", 500, core.parse("{\"error\":\"java.lang.IllegalStateException\"}"))));
        assertEquals("{\"state\":\"running\",\"summary\":\"still running after 60 s: the outcome will show here\","
                + "\"answered\":false}", json(core.run("actionOutcome", 202, core.parse("{}"))));
        assertEquals("{\"state\":\"error\",\"summary\":\"another action of this panel is running\",\"answered\":false}",
                json(core.run("actionOutcome", 409, core.parse("{}"))));
        assertEquals("{\"state\":\"error\",\"summary\":\"refused (403): no\",\"answered\":false}",
                json(core.run("actionOutcome", 403, core.parse("{\"text\":\"no\"}"))));
        assertEquals("{\"state\":\"error\",\"summary\":\"refused (400)\",\"answered\":false}",
                json(core.run("actionOutcome", 400, core.parse("null"))));
    }

    /** {@code text} as the body of a JSON string. */
    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
