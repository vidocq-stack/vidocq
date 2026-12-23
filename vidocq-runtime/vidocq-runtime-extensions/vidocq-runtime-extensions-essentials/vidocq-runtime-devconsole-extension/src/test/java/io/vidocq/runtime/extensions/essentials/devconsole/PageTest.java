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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rules the page's files keep, read from the resources the console serves: nothing loaded from elsewhere, nothing
 * the console's Content-Security-Policy would block, and no panel text ever parsed as markup.
 */
class PageTest {

    /** Every file of the page. */
    private static final List<String> FILES = List.of("index.html", "console.css", "console.js", "favicon.svg",
            "editor-core.js", "editor.js");
    /** The page's scripts: console.js, which the index loads, and the modules it imports. */
    private static final List<String> SCRIPTS = FILES.stream().filter(name -> name.endsWith(".js")).toList();
    /** An import statement of a module, and the module it names. */
    private static final Pattern IMPORT = Pattern.compile("(?m)^import .* from \"([^\"]+)\";$");
    /** The absolute URLs the page may hold, never fetched: the SVG namespace, and the licenses in its headers. */
    private static final List<String> NAMES = List.of("http://www.w3.org/2000/svg",
            "https://www.eclipse.org/legal/epl-2.0/", "https://www.gnu.org/licenses/old-licenses/gpl-2.0.html",
            "https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12");

    private static String file(String name) {
        String path = DevConsoleExtension.PAGE_RESOURCES + "/" + name;
        try (InputStream in = PageTest.class.getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in, "the page has no " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void theIndexDeclaresItsCharsetAndLoadsItsOwnFilesOnly() {
        String index = file("index.html");

        assertTrue(index.contains("<meta charset=\"utf-8\">"), "the server adds no charset to text/html");
        assertTrue(index.contains("<link rel=\"stylesheet\" href=\"console.css\">"), index);
        assertTrue(index.contains("<script type=\"module\" src=\"console.js\"></script>"), index);
        assertTrue(index.contains("<link rel=\"icon\" href=\"favicon.svg\" type=\"image/svg+xml\">"), index);
        Matcher references = Pattern.compile("(?:src|href)=\"([^\"]*)\"").matcher(index);
        while (references.find()) {
            assertTrue(FILES.contains(references.group(1)), "a file the page does not have: " + references.group(1));
        }
    }

    @Test
    void theIndexHoldsNothingTheContentSecurityPolicyBlocks() {
        String index = file("index.html");

        assertFalse(Pattern.compile("<script(?![^>]*\\ssrc=)", Pattern.CASE_INSENSITIVE).matcher(index).find(),
                "an inline script: default-src 'self' blocks it");
        assertFalse(Pattern.compile("<style", Pattern.CASE_INSENSITIVE).matcher(index).find(), "an inline style");
        assertFalse(Pattern.compile("\\sstyle=", Pattern.CASE_INSENSITIVE).matcher(index).find(),
                "a style attribute");
        assertFalse(Pattern.compile("\\son[a-z]+=", Pattern.CASE_INSENSITIVE).matcher(index).find(),
                "an event handler attribute");
    }

    @Test
    void noFileLoadsAnythingFromElsewhere() {
        for (String name : FILES) {
            String text = file(name);
            for (String allowed : NAMES) {
                text = text.replace(allowed, "");
            }
            assertFalse(Pattern.compile("https?:|//[a-z0-9.-]+\\.[a-z]{2,}/", Pattern.CASE_INSENSITIVE)
                    .matcher(text).find(), name + " names another site: no CDN, no web font");
            assertFalse(text.contains("@import"), name);
            assertFalse(text.contains("url("), name + " loads a file from its style");
        }
    }

    @Test
    void theScriptNeverParsesTextAsMarkup() {
        for (String name : SCRIPTS) {
            String script = file(name);
            for (String sink : List.of("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(",
                    "new Function", "setAttribute(\"style\"", "srcdoc", "import(")) {
                assertFalse(script.contains(sink), name + " uses " + sink + ": every text goes through textContent");
            }
        }
        String script = file("console.js");
        assertTrue(script.contains("textContent"), script.length() + " characters and no textContent");
    }

    @Test
    void anActionIsASameOriginJsonPostWithTheTokenConfirmedInline() {
        String script = file("console.js");

        assertTrue(script.contains("method: \"POST\""), "an action is a POST");
        assertTrue(script.contains("\"Content-Type\": \"application/json\""), "a body a cross-site form cannot send");
        assertTrue(script.contains("\"X-Vidocq-Console-Token\": token"), "the token of the boot");
        assertTrue(script.contains("meta[name=\"vidocq-console-token\"]"), "read from the page's own document");
        assertFalse(script.contains("console.actionToken"), "never from the snapshot");
        assertTrue(script.contains("\"X-Vidocq-Console-Secret\": secret"),
                "on a console open to the network, the secret the developer typed instead");
        assertTrue(script.contains("console.actionAccess"), "which of the two the snapshot says");
        assertTrue(script.contains("fetch(\"api/action/"), "to the console itself, never another origin");
        assertFalse(Pattern.compile("(?<![\\w.])(confirm|alert|prompt)\\(|window\\.(confirm|alert|prompt)")
                .matcher(script).find(), "a blocking dialog: the confirmation is asked inline");
    }

    @Test
    void theScriptTouchesLocalStorageInsideATryOnly() {
        for (String name : SCRIPTS) {
            List<String> uses = file(name).lines()
                    .filter(line -> !line.strip().startsWith("//") && !line.strip().startsWith("*"))
                    .filter(line -> line.contains("localStorage"))
                    .toList();

            assertEquals(name.equals("console.js") ? 2 : 0, uses.size(),
                    "one read, one write, in console.js only: " + name + " " + uses);
            for (String use : uses) {
                assertTrue(use.contains("try {") && use.contains("catch"), "a private window may refuse it: " + use);
            }
        }
    }

    @Test
    void theEditorCoreTouchesNothingOfThePageSoThatGraalJsRunsIt() {
        String code = file("editor-core.js").replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "");

        for (String global : List.of("document", "window", "navigator", "requestAnimationFrame", "localStorage",
                "globalThis")) {
            assertFalse(Pattern.compile("\\b" + global + "\\b").matcher(code).find(), "editor-core.js uses " + global);
        }
        assertEquals(List.of(), IMPORT.matcher(code).results().map(m -> m.group(1)).toList(), "it imports nothing");
        assertTrue(code.contains("export const jsonLanguage = Object.freeze({"), "the JSON language");
        assertTrue(code.contains("export function queryLanguage() {"), "the query language");
    }

    @Test
    void theEditorImportsTheCoreAndDrawsItsTextWithTextContent() {
        String editor = file("editor.js");

        assertEquals(List.of("./editor-core.js"), IMPORT.matcher(editor).results().map(m -> m.group(1)).toList());
        assertTrue(editor.contains("export function createEditor({ language, data, value, rows, label, onDraw, needsData })"),
                "spec §4");
        assertTrue(editor.contains("span.textContent = text.slice(part.from, part.to);"), "the <pre>'s text, as text");
        assertTrue(editor.contains("if (frame === 0) frame = requestAnimationFrame("), "one draw per frame at most");
        assertTrue(editor.contains("const LIMIT = 100_000;"), "past 100 000 characters, a plain textarea");
        assertTrue(editor.contains("diagnostics = safely(() => language.diagnose(text, data), []);"),
                "a schema the language chokes on never breaks the page");
        assertTrue(editor.contains("document.execCommand(\"insertText\", false, insert)"), "Ctrl+Z undoes an edit");
        assertTrue(editor.contains("textarea.setRangeText(insert, from, to, \"end\");"),
                "where the browser refuses execCommand");
        assertTrue(editor.contains("event.key === \" \" && event.ctrlKey"), "Ctrl+Space opens the completion list");
        assertTrue(editor.contains("event.code === \"KeyF\" && event.shiftKey && event.altKey"), "Shift+Alt+F formats");
        assertTrue(editor.contains("if (event.isComposing || MODIFIERS.has(event.key)) return;"),
                "Shift pressed before Tab does not cancel the Escape of Escape then Shift+Tab");
        assertTrue(editor.contains("if (tab && leaving) return;"), "Escape then Tab leaves the editor");
        assertTrue(editor.contains("if (isShortcut(event.key, event.ctrlKey, event.altKey, event.metaKey)) return;"),
                "a bracket typed with Option (a French Mac keyboard) or AltGr is paired too");
        assertFalse(editor.contains("if (event.ctrlKey || event.metaKey || event.altKey) return;"),
                "Option alone no longer stops the smart keystrokes");
        assertTrue(editor.contains("if (completion && (start < completion.from || end > completion.to)) closeList();"),
                "the list closes when the caret leaves what it would replace, so Enter never accepts at a stale place");
        assertTrue(editor.contains("popup.style.left = Math.max(0, Math.min(point.left, box.clientWidth - width))"),
                "the completion list never past the editor's right edge");
        assertTrue(editor.contains("const up = frameTop + below + height > window.innerHeight"
                + " && frameTop + above >= 0;"),
                "over the caret when the window has no room below");
        assertTrue(editor.contains("document.elementsFromPoint(x, y)"), "the tooltip of what the pointer is on");
        assertTrue(editor.contains("el(\"button\", \"ed-format\", \"Format\")"), "the Format button");
    }

    @Test
    void setDataGivesTheEditorOtherDataAndKeepsItsTextAndCaret() {
        String editor = file("editor.js");
        String setData = editor.substring(editor.indexOf("    setData(next, why) {"),
                editor.indexOf("    disable(on) {"));

        assertTrue(editor.contains("tokens = safely(() => language.tokenize(text, data), []);"),
                "a query's tokens depend on its vocabulary");
        assertTrue(editor.contains("formatted = language.format(textarea.value, data);"), "and its format");
        assertTrue(setData.contains("data = next;") && setData.contains("closeList();")
                && setData.contains("schedule();"), "colours and diagnostics again, the list closed (query spec §4)");
        assertFalse(setData.contains("textarea.value") || setData.contains("setSelectionRange"),
                "the vocabulary arriving while the user types loses neither the text nor the caret");
        assertTrue(editor.contains("note.textContent = [limit, counts, formatNote, dataNote]"),
                "no vocabulary: <status> said under the editor");
        assertTrue(editor.contains("if (onDraw) safely(() => onDraw(text), null);"),
                "after each draw, in its animation frame: the parameters follow the query");
        assertTrue(editor.contains("export { jsonLanguage, queryLanguage, FORMAT_EXAMPLES };"));
    }

    @Test
    void aQueryFieldWithoutItsLanguageCannotBeFormatted() {
        String editor = file("editor.js");
        String console = file("console.js");

        assertTrue(editor.contains("const lacksData = () => needsData === true && (data === null || data === undefined);"),
                "a field that needs its vocabulary says when it has none");
        assertTrue(editor.contains("format.disabled = locked || lacksData();"),
                "Format is off while the vocabulary has not arrived, and after it failed");
        assertTrue(editor.contains("if (lacksData()) {"), "Shift+Alt+F and the button share the guard");
        assertTrue(console.contains("rows: 5, label: path, needsData: true"),
                "the query editors of a panel's language wait for it before they format");
    }

    @Test
    void theKeystrokesOfAQueryFollowItsDataAndASqlCommentIsDimmed() {
        String editor = file("editor.js");

        assertTrue(editor.contains(
                "const paired = key.length === 1 && pairsOf(language, data).some((p) => p.includes(key));"),
                "a SQL dialect pairs its identifier quote too");
        assertTrue(editor.contains("textarea.selectionEnd,\n      key, data), null);"),
                "the keystrokes read the quotes of the query's data");
        assertTrue(rule(file("console.css"), ".ed-comment {").contains("var(--faint)"), "a SQL comment, dimmed");
    }

    @Test
    void theEditorColoursItsTokensWithTheViewersColoursInEveryTheme() {
        String style = file("console.css");

        for (String kind : List.of("key", "string", "number", "literal", "punct")) {
            assertTrue(rule(style, ".ed-" + kind + " {").contains("var(--json-" + kind + ")"), "the viewer's " + kind);
        }
        assertTrue(rule(style, ".ed-invalid {").contains("var(--crit)"), "an invalid run");
        assertTrue(rule(style, ".ed-error {").contains("var(--crit)"), "an error, a red wavy underline");
        assertTrue(rule(style, ".ed-warning {").contains("var(--warn)"), "a warning, an orange one");
        for (String opening : List.of(":root {", ":root:not([data-theme=\"light\"]) {",
                ":root[data-theme=\"dark\"] {")) {
            String theme = rule(style, opening);
            assertTrue(theme.contains("--crit:") && theme.contains("--warn:"), "both colours in " + opening);
        }
        assertTrue(rule(style, ".ed-text {").contains("color: transparent"), "the textarea shows the <pre>'s text");
        assertTrue(rule(style, ".ed-pre, .ed-text, .ed-mirror {").contains("white-space: pre-wrap"),
                "the <pre>, the textarea and the caret's mirror wrap alike");
    }

    @Test
    void theQueryTokensHaveSevenDistinctColoursInEveryTheme() {
        String style = file("console.css");

        for (String kind : List.of("keyword", "function", "target", "attribute", "parameter")) {
            assertTrue(rule(style, ".ed-" + kind + " {").contains("var(--code-" + kind + ")"), kind);
        }
        assertTrue(rule(style, ".ed-identifier {").contains("var(--ink)"), "a name the vocabulary does not know");
        assertTrue(rule(style, ".ed-operator {").contains("var(--json-punct)"));
        for (String opening : List.of(":root {", ":root:not([data-theme=\"light\"]) {",
                ":root[data-theme=\"dark\"] {")) {
            String theme = rule(style, opening);
            List<String> colours = List.of("--code-keyword", "--code-function", "--code-target", "--code-attribute",
                    "--code-parameter", "--json-string", "--json-number").stream().map(name -> {
                        Matcher value = Pattern.compile(Pattern.quote(name) + ":\\s*(#[0-9A-Fa-f]{6});").matcher(theme);
                        assertTrue(value.find(), name + " in " + opening);
                        return value.group(1).toUpperCase(Locale.ROOT);
                    }).toList();
            assertEquals(7, colours.stream().distinct().count(), "each distinct in " + opening + ": " + colours);
        }
    }

    @Test
    void theStyleFollowsTheSystemThemeAndUsesSystemFonts() {
        String style = file("console.css");

        assertTrue(style.contains("@media (prefers-color-scheme: dark)"), "a dark theme");
        assertTrue(style.contains("ui-monospace"), "the data in the system's monospace font");
        assertFalse(style.contains("IBM Plex"), "a web font the page would have to load");
    }

    @Test
    void theStyleDefinesEveryJsonTokenInTheLightThemeAndInBothDarkBlocks() {
        String style = file("console.css");
        String light = rule(style, ":root {");
        String system = rule(style, ":root:not([data-theme=\"light\"]) {");
        String forced = rule(style, ":root[data-theme=\"dark\"] {");

        assertTrue(style.indexOf("@media (prefers-color-scheme: dark)")
                < style.indexOf(":root:not([data-theme=\"light\"]) {"), "the system's dark theme is a media query");
        for (String token : List.of("--json-key", "--json-string", "--json-number", "--json-literal",
                "--json-punct")) {
            assertTrue(light.contains(token + ":"), token + " in the light theme");
            assertTrue(system.contains(token + ":"), token + " in the system's dark theme");
            assertTrue(forced.contains(token + ":"), token + " in data-theme=\"dark\"");
        }
    }

    @Test
    void everyJsonThePageShowsGoesThroughTheViewer() {
        String script = file("console.js");

        assertTrue(script.contains("function jsonViewer(text, nodes)"), "the viewer, written once");
        assertFalse(script.contains("prettyJson"), "the viewer replaced prettyJson everywhere");
        assertTrue(script.contains("const JSON_BIG = 500"), "past 500 values, the first level only is open");
        assertTrue(script.contains("event.altKey"), "Alt+click flips a node and everything under it");
        for (String tool : List.of("\"Expand all\"", "\"Collapse all\"", "\"Copy\"", "\"Clipboard refused\"")) {
            assertTrue(script.contains(tool), "the viewer's tools: " + tool);
        }
        assertTrue(script.contains("navigator.clipboard.writeText(viewer.text())"), "Copy goes through the clipboard");
        assertTrue(script.contains("if (!viewer) return { view: el(\"pre\", \"result-body\", text), tools: null };"),
                "a body that does not parse is shown as text");
        assertTrue(script.contains("context.source") && script.contains("JSON.rawJSON"),
                "an integer past 2^53 is shown and copied as the server sent it");
    }

    @Test
    void anActionPublishesEveryOutcomeToItsOutletWithTheWordingOfToday() {
        String script = file("console.js");

        assertTrue(script.contains("function actionRow(panelId, action, outlet, selection, folded)"),
                "where results show is the outlet's");
        assertTrue(script.contains("function inlineOutlet(actionId, panelId)"), "the panel's own bar keeps its look");
        assertTrue(script.contains("const started = performance.now();"), "the round trip the page measures");
        for (String wording : List.of("\"No token: reload the page.\"", "\"the console did not answer\"")) {
            assertTrue(script.contains(wording), "the wording the page uses today: " + wording);
        }
        // what an answer says is the core's, the same for a form and for a row's tick
        assertTrue(script.contains("actionOutcome(response.status, answer)"), "the answer read by the core");
        String core = file("editor-core.js");
        for (String wording : List.of("\"another action of this panel is running\"",
                "\"still running after 60 s: the outcome will show here\"", "\"failed: \" + answer.error",
                "\"refused (\" + status + \")\"")) {
            assertTrue(core.contains(wording), "the wording the page uses today: " + wording);
        }
    }

    /**
     * An edit column (dev-console-panels.adoc, "An edit column"): an Edit button turns the value cell of its row into
     * a field with a tick and a cross, icon buttons with an accessible name; the tick or Enter sends the action of the
     * cell through the same POST as a form, the cross or Escape puts the cell back and sends nothing. A poll keeps an
     * open edit and its text; a changed row gets a reset button, sent without a dialog.
     */
    @Test
    void anEditColumnTurnsItsRowsValueIntoAFieldWithATickAndACross() {
        String script = file("console.js");

        assertTrue(file("editor-core.js").contains("export const EDIT_COLUMN = \"edit\";"), "PanelSample.EDIT_COLUMN");
        assertTrue(script.contains("const plan = readEdit(cell, columns);"), "the cell read by the core");
        assertTrue(script.contains("const field = editField(plan);"), "the field follows the key's type");
        assertTrue(script.contains("editBody(edit.plan, edit.read())"), "what the tick sends is the core's");
        assertTrue(script.contains("const undo = undoCall(plan);"), "the reset is offered on a changed row only");
        assertTrue(script.contains("keptEdit(open.identity, columns, rows)"), "a poll keeps an open edit");
        assertTrue(script.contains("editKey(event.key)"), "Enter applies, Escape cancels");
        assertTrue(script.contains("callAction(panelId, "), "the POST of a form, its Origin and its token");
        for (String name : List.of("\"Edit\"", "\"Apply\"", "\"Cancel\"")) {
            assertTrue(script.contains(name), "an accessible name: " + name);
        }
        for (String icon : List.of("\"\\u2713\"", "\"\\u2715\"", "\"\\u21BA\"")) {
            assertTrue(script.contains(icon), "an icon button: " + icon);
        }
        String style = file("console.css");
        assertTrue(rule(style, "button.icon {").contains("line-height: 1"), "an icon button as high as the row");
        assertTrue(rule(style, ".ext.sample td.editing {").contains("padding-top: 0"),
                "the field takes the padding the text had: the row does not jump");
        assertTrue(rule(style, ".edit-error {").contains("var(--crit)"), "a refusal under the field");
    }

    /**
     * The actions the rows reach leave the panel's bar: the one a row edits with is folded into one line, its label
     * as summary, its fields and a tick; the one a row resets with is not drawn at all.
     */
    @Test
    void theActionsTheRowsReachLeaveTheBar() {
        String script = file("console.js");

        assertTrue(script.contains("const reached = rowActions(panel.sample);"), "read from the sample");
        assertTrue(script.contains("el(\"details\", \"action-fold\")"), "one folded line");
        assertTrue(script.contains("reached.undos.includes(row.id) && !reached.edits.includes(row.id)"),
                "a reset reached from the rows only is not drawn");
        assertTrue(script.contains("rowActions(panel.sample)"), "a change of them draws the panel again");
    }

    @Test
    void aGroupTabPicksOneActionAndShowsItsResultApartThenItsHistory() {
        String script = file("console.js");

        assertTrue(script.contains("function groupTab(panelId, name, rows, state, open)"), "a tab per group");
        assertTrue(script.contains("el(\"select\", \"action-select\")"), "a native combo of the group's actions");
        assertTrue(script.contains("rows.length > FILTER_FROM"), "a filter past ten actions of the group");
        assertTrue(script.contains("formSlot.replaceChildren(byId.get(id).root)"),
                "the selected action's own form, kept while it is typed in");
        assertTrue(script.contains("byId.has(state.chosen.get(name))"),
                "a selected action a dev reload removed falls back to the group's first");
        assertTrue(script.contains("function resultBlock(result, actionId, panelId)"),
                "the result, apart from the form");
        assertTrue(script.contains("\"No call yet\""), "before the first call");
        assertTrue(script.contains("function sampleTable(value, panelId, keep, holder)"),
                "a table filtered to a group");
        assertTrue(script.contains("(id) => groupOf.get(id) === name"), "the rows of this group's actions only");
        assertTrue(script.contains("if (keep && !kept) return el(\"p\", \"absent\", \"No call yet\");"),
                "a history with no row of the group says so");
    }

    @Test
    void aPanelWhoseActionsHaveGroupsGetsSubTabsMonitoringFirst() {
        String script = file("console.js");

        assertTrue(script.contains("const MONITORING = \"\""), "Monitoring's id, which no group has");
        assertTrue(script.contains("[[MONITORING, \"Monitoring\"], ...[...byGroup.keys()].map((g) => [g, g])]"),
                "Monitoring first, then one tab per group in order of first appearance");
        assertTrue(script.contains("strip.setAttribute(\"role\", \"tablist\")"), "the markup of the top tabs");
        assertTrue(script.contains("const box = byGroup.size ? el(\"div\", \"subpanel\") : panelArea;"),
                "a panel without a grouped action renders as before");
        assertTrue(script.contains("body.hidden = tabId !== id"), "a sub-tab is shown, never drawn again");
        assertTrue(script.contains("v.columns.includes(REPLAY_COLUMN)"), "the replay tables move to the group tabs");
        assertTrue(script.contains("store(SUBTAB_KEY + panel.id, id)"), "the open sub-tab is remembered");
        assertTrue(script.contains("if (!byGroup.has(state.tab)) state.tab = MONITORING;"),
                "a group a dev reload removed falls back to Monitoring");
        assertTrue(script.contains("state.results.delete(id)"), "the result of a removed action is forgotten");
        assertFalse(script.contains("action-group"), "grouped actions are no longer folded sections");
    }

    @Test
    void aServerOutcomeKeepsTheBodyOfThisPagesOwnCallOnlyAndADevReloadKeepsTheResults() {
        String script = file("console.js");

        assertTrue(script.contains("sent.answered ? { millis: sent.millis, answer: sent.answer, mine: true }"),
                "the answer of this page's own call is marked as such");
        assertTrue(script.contains("const own = current && current.mine && current.state !== \"running\" ? current : null;"),
                "a newer server outcome carries the body over only from this page's own call, once");
        assertTrue(script.contains("if (actions.length) for (const id of [...state.results.keys()])"),
                "a snapshot taken while a dev reload has no action yet forgets no result");
    }

    @Test
    void aPolledTableKeepsItsScrollingBoxSoItsHorizontalScrollSurvives() {
        String script = file("console.js");

        assertTrue(script.contains("function redrawTable(holder, next)"), "one way to redraw a polled table");
        assertTrue(script.contains("box.replaceChildren(...next.childNodes);"),
                "the new table goes into the scrolling box already on the page, which a drag keeps holding");
        assertTrue(script.contains("box.scrollLeft = left;"), "the horizontal scroll is put back");
        assertTrue(script.contains("redrawTable(holder, sampleTable(value, panelId, keep, holder));"),
                "a sample's table, drawn by drawSampleTable");
        assertTrue(script.contains("drawSampleTable(holder, value, panel.id, null)"), "a panel's tables");
        assertTrue(script.contains("drawSampleTable(holder, value, panelId, (id) => groupOf.get(id) === name)"),
                "a group tab's history");
        assertFalse(script.contains("holder.replaceChildren(value.kind"), "no table redrawn with a new scrolling box");
    }

    @Test
    void aSampleTableAlignsAColumnOfNumbersAndCutsALongCellThatItsTitleShowsWhole() {
        String script = file("console.js");
        String table = script.substring(script.indexOf("function sampleTable("),
                script.indexOf("function redrawTable("));

        assertTrue(table.contains("el(\"table\", \"ext sample\")"), "a sample's table, cut; a report's is not");
        assertTrue(table.contains("const numeric = numericColumns(value.rows || []);"),
                "a column is numeric when every cell is a number, not one cell alone in a column of text");
        assertTrue(table.contains("numeric[i] ? \"n\" : null"), "the column decides the alignment");
        assertFalse(table.contains("/^\\d+$/.test(cell) ? \"n\""), "no cell aligned alone");
        assertTrue(table.contains("if (cell.length > LONG_CELL) td.title = cell;"),
                "a cut cell shows the whole of it on hover");
        assertTrue(rule(file("console.css"), ".ext.sample td {").contains("max-width: 48ch"),
                "a long value does not push the next columns out of sight");
        assertTrue(rule(file("console.css"), ".ext.sample td {").contains("text-overflow: ellipsis"), "it is cut visibly");
    }

    /** The declarations of the first rule of {@code style} that starts with {@code opening}, to its closing brace. */
    private static String rule(String style, String opening) {
        int start = style.indexOf(opening);
        assertTrue(start >= 0, "no rule " + opening);
        return style.substring(start, style.indexOf('}', start));
    }

    @Test
    void jsonArgumentsGetAFormWhenFormShapeAcceptsTheirSchemaAndTheEditorOtherwise() {
        String script = file("console.js");

        assertTrue(script.contains("function formShape(schema)"), "the form's rule, written once");
        assertFalse(script.contains("isFlatSchema"), "formShape replaced it");
        assertTrue(script.contains("\"$ref\""), "a $ref is never a form");
        assertTrue(script.contains("function jsonField(argument, panelId)"), "a json argument's field");
        assertTrue(script.contains("const editor = createEditor({ language: jsonLanguage, data: schema,"),
                "the JSON mode is the editor, checking against the argument's schema");
        assertFalse(script.contains("\"json-editor\""), "no raw textarea left");
        assertTrue(script.contains("return editor.value();"), "the editor's own text is sent: no id past 2^53 rounded");
        assertTrue(script.contains("const REPLAY_COLUMN = \"replay\""), "PanelSample.REPLAY_COLUMN");
        assertTrue(script.contains("const MASKED = \"***\""), "a masked value is not replayed");
        assertTrue(script.contains("const FILTER_FROM = 10"), "a filter past ten actions");
        assertTrue(script.contains("\"Exchange\""), "the details folded under Exchange");
    }

    @Test
    void aPanelChoiceShowsItsGroupAloneAndFillsTheSelectorsArgument() {
        String script = file("console.js");

        assertTrue(script.contains("const CHOICE_KEY = \"vidocq.devconsole.choice.\";"), "kept per panel");
        assertTrue(script.contains("const choices = selector ? choicesOf(panel) : [];"), "the sample's groups");
        assertTrue(script.contains("card.hidden = group.name !== state.choice;"), "Monitoring shows the chosen group");
        assertTrue(script.contains("formArguments(action, selection ? selection.selector : null)"),
                "the form leaves the selector's argument out");
        assertTrue(script.contains("body[selection.selector.argument] = choice;"), "and the page sends the choice");
        assertTrue(script.contains("replayChoice(values, selection.selector, selection.choices)"),
                "a replay of a choice switches the dropdown");
    }

    @Test
    void theConsoleImportsTheEditorAndNoOtherScript() {
        String script = file("console.js");

        assertEquals(List.of("./editor.js"), IMPORT.matcher(script).results().map(m -> m.group(1)).distinct().toList());
        assertTrue(script.contains(
                "import { createEditor, jsonLanguage, queryLanguage, readRows, rowsCsv, FORMAT_EXAMPLES } "
                        + "from \"./editor.js\";"));
        assertEquals(1, Pattern.compile("<script").matcher(file("index.html")).results().count(),
                "the index still loads console.js only");
    }

    @Test
    void aNestedObjectIsAFieldsetWhoseMissingFieldsAreRefusedByTheirPath() {
        String script = file("console.js");

        assertTrue(script.contains("const group = el(\"fieldset\", \"json-group\");"), "a fieldset per nested object");
        assertTrue(script.contains("group.append(el(\"legend\", null, f.name + (f.required ? \" *\" : \"\")"),
                "its name the legend, starred when required");
        assertTrue(script.contains("if (!nested || !isObject(p) || p.type !== \"object\" || !isObject(p.properties)"),
                "one level of nesting, and an object that lists its properties");
        assertTrue(script.contains("throw new Error(prefix + f.name + \" is required\")"), "entity.title is required");
        assertTrue(script.contains("if (!f.required && Object.keys(inner).length === 0) continue;"),
                "an optional nested object left empty is not sent");
        assertTrue(script.contains("required: !readOnly && required.has(name)"),
                "a readOnly property is never required");
        assertTrue(script.contains("(f.readOnly ? \" (generated)\" : \"\")"), "a readOnly property says so");
        assertTrue(script.contains(
                "input.placeholder = f.readOnly ? \"generated\" : FORMAT_EXAMPLES.get(definition.format) || \"\";"),
                "the placeholder: generated, or the shape of a date, a time, a date-time, a uuid");
        assertTrue(script.contains(": p.type === \"object\" ? skeleton(p)"),
                "the skeleton, required keys at each level");
        assertTrue(script.contains(".map(([k, v]) => [k, isObject(v) ? unmasked(v) : v])"), "masked values, at depth");
        assertTrue(rule(file("console.css"), ".action .json-group {").contains("flex-basis: 100%"),
                "a line of its own");
    }

    @Test
    void aStringPropertyOfFormatTextareaIsAMultiLineFieldOfTheForm() {
        String script = file("console.js");
        String style = file("console.css");

        assertTrue(script.contains("} else if (kind === \"string\" && definition.format === \"textarea\") {"),
                "a string property of \"format\": \"textarea\", and only such a property, gets a textarea");
        assertTrue(script.contains("input = el(\"textarea\", \"json-text\");"), "a textarea of its own class");
        assertTrue(script.contains("input.rows = 4;"), "four lines to start with");
        assertTrue(script.contains("wrap.classList.add(\"wide\");"), "on a line of its own");
        String textarea = rule(style, ".action textarea.json-text {");
        assertTrue(textarea.contains("var(--mono)"), "monospace, as the JSON editor");
        assertTrue(textarea.contains("resize: vertical"), "taller when dragged");
        assertTrue(rule(style, ".action .arg.wide {").contains("flex-basis: 100%"), "the whole width of the form");
    }

    @Test
    void aCsvOrSqlResultIsTextWithADownloadThatSendsNoRequest() {
        String script = file("console.js");

        assertTrue(script.contains("import { downloadOf, downloadName } from \"./editor.js\";"),
                "which types download, and the file's name, come from the pure half");
        assertTrue(script.contains("const download = downloadOf(answer.contentType);"),
                "PanelAction.ActionResult.CSV and SQL");
        assertTrue(script.contains("return { view: el(\"pre\", \"result-body\", answer.body), "
                + "tools: downloadTools(answer.body, actionId, download) };"), "shown as text, with Download");
        assertTrue(script.contains("new Blob([text], { type: download.blob })"),
                "saved as the browser holds it, in UTF-8");
        assertTrue(script.contains("link.download = downloadName(actionId, new Date(), download);"),
                "<action id>-<yyyyMMdd-HHmmss>.<csv or sql>");
        assertTrue(script.contains("URL.revokeObjectURL(url)"), "the Blob is released");
        String download = script.substring(script.indexOf("function downloadTools("),
                script.indexOf("function answerBody("));
        assertFalse(download.contains("fetch("), "a download sends no request");
        assertEquals(2, Pattern.compile(Pattern.quote("answerBody(answer, result.nodes.body, actionId, panelId)"))
                .matcher(script).results().count(), "a group tab's result block and the panel's own bar");
    }

    @Test
    void aRowsResultIsATableWithATableJsonSwitchAndCopyAsCsv() {
        String script = file("console.js");
        String style = file("console.css");
        int start = script.indexOf("function rowsBody(");
        String rows = script.substring(start, script.indexOf("// ---", start));

        assertTrue(script.contains("const isRowsType = (type) => typeof type === \"string\""
                + " && type.startsWith(\"application/x-rows+json\");"), "PanelAction.ActionResult.TABLE");
        assertTrue(script.contains("const rows = readRows(answer.body);"), "its shape checked by editor-core.js");
        assertTrue(script.contains("return rows ? rowsBody(rows, answer.body, nodes, panelId) "
                + ": textOrJson(answer.body, true, nodes);"), "a body of another shape is shown as any other JSON");
        for (String tool : List.of("\"Table\"", "\"JSON\"", "\"Copy as CSV\"", "\"Clipboard refused\"")) {
            assertTrue(rows.contains(tool), "the result's bar: " + tool);
        }
        assertTrue(rows.contains("navigator.clipboard.writeText(rowsCsv(rows))"), "the rows as CSV, by editor-core.js");
        assertTrue(rows.contains("const viewer = mode === \"json\" ? jsonViewer(text, nodes) : null;"),
                "JSON is the viewer of today on the same body");
        assertTrue(rows.contains("switchedBody(\"rows\", \"Table\", text, nodes, rowsViews,")
                && rows.contains("views.set(nodes, mode);"), "a redraw of the same result keeps the view chosen");
        assertTrue(rows.contains("td.textContent = \"NULL\";") && rows.contains("td.className = \"rows-null\";"),
                "NULL, dimmed, never an empty string");
        assertTrue(script.contains("const MAX_CELL = 200;") && rows.contains("td.title = whole;"),
                "a long value cut, the whole of it in the cell's title");
        assertTrue(rows.contains("\"more rows not shown\""), "said under the rows");
        assertTrue(rows.contains("rows.columns[i].name === REPLAY_COLUMN ? replayButton(panelId, cell) : null"),
                "a replay column fills another action's form, as a sample table's does");
        assertFalse(rows.contains("fetch("), "a table, a switch and a copy send no request");
        assertTrue(rule(style, "table.rows th {").contains("position: sticky"), "the header stays in view");
        assertTrue(rule(style, ".rows-scroll {").contains("overflow: auto"), "the table scrolls inside the result");
        assertTrue(rule(style, "table.rows td.rows-null {").contains("var(--faint)"), "NULL dimmed");
        assertTrue(file("editor.js").contains("export { readRows, rowsCsv } from \"./editor-core.js\";"),
                "editor.js passes the pure half on to console.js, its only import");
    }

    @Test
    void aGraphAnswerIsDrawnInSvgWithItsFactsOnAClick() {
        String script = file("console.js");
        String style = file("console.css");
        int start = script.indexOf("// ------------------------------------------------------------------------------"
                + "------------------ a graph");
        String graph = script.substring(start, script.indexOf("// ---", start + 10));

        assertTrue(script.contains("const isGraphType = (type) => typeof type === \"string\""
                + " && type.startsWith(\"application/x-graph+json\");"), "PanelAction.ActionResult.GRAPH");
        assertTrue(script.contains("const graph = readGraph(answer.body);"), "its shape checked by editor-core.js");
        assertTrue(script.contains("return graph ? graphBody(graph, answer.body, nodes) "
                + ": textOrJson(answer.body, true, nodes);"), "a body of another shape is shown as any other JSON");
        assertTrue(graph.contains("switchedBody(\"graph\", \"Graph\", text, nodes, graphViews,"),
                "Graph / JSON, kept across redraws");
        assertTrue(graph.contains("const layout = graphLayout(graph);"), "laid out by editor-core.js");
        assertTrue(graph.contains("svgEl(\"svg\"") && graph.contains("tabindex: 0"),
                "SVG boxes the keyboard reaches");
        assertTrue(graph.contains("graphChosen.set(nodes, id);"), "the chosen box kept across redraws");
        assertTrue(graph.contains("dd.textContent = value;") && !graph.contains("innerHTML"), "facts as text");
        assertFalse(graph.contains("fetch("), "a graph sends no request");
        assertTrue(rule(style, ".graph-scroll {").contains("overflow: auto"), "a large graph scrolls in its box");
        assertTrue(rule(style, ".graph-edge.dashed path {").contains("stroke-dasharray"), "a dashed edge");
    }

    @Test
    void aRowsMenuFillsTheTargetFormAndSendsNothing() {
        String script = file("console.js");
        String style = file("console.css");
        int start = script.indexOf("function rowsBody(");
        String rows = script.substring(start, script.indexOf("// ---", start));

        assertTrue(rows.contains("rows.menu.filter((entry) => actionRows.has(actionKey(panelId, entry.action)))"),
                "an entry whose action the panel lacks is left out");
        assertTrue(rows.contains("const values = menuArguments(entry, text, [...picked]);")
                && rows.contains("row.fill(values);"), "it fills the form, as a replay does");
        assertTrue(rows.contains("addEventListener(\"contextmenu\"") && rows.contains("event.preventDefault();"),
                "a right-click opens the menu");
        assertTrue(rows.contains("event.key === \"Escape\""), "Escape closes it");
        assertTrue(rows.contains("rowsPicks.get(nodes)"), "the selection is kept across redraws");
        assertTrue(rows.contains("setAttribute(\"role\", \"menu\")")
                && rows.contains("setAttribute(\"role\", \"menuitem\")"), "a menu to assistive technologies");
        assertFalse(rows.contains("fetch("), "nothing is sent from the menu");
        assertTrue(rule(style, ".row-menu {").contains("position: fixed"), "the menu opens at the pointer");
        assertTrue(file("editor.js").contains("export { menuArguments } from \"./editor-core.js\";"));
    }

    @Test
    void aCsvTextareaGetsAChooseFileThatReadsALocalFileOfAtMost60KiB() {
        String script = file("console.js");
        String style = file("console.css");

        assertTrue(script.contains("if (definition.contentMediaType === \"text/csv\") chooser = fileChooser(input);"),
                "a textarea whose schema says text/csv, and only such a one");
        assertTrue(script.contains("file.type = \"file\";") && script.contains("file.accept = \".csv,text/csv\";"),
                "a native file input for CSV files");
        assertTrue(script.contains("const MAX_FILE_BYTES = 60 * 1024;"), "under the console's 64 KiB request");
        assertTrue(script.contains("\"the file is larger than 60 KiB\""), "said under the field");
        assertTrue(script.contains("read(\"UTF-8\");"), "read in the browser, as UTF-8 first");
        assertTrue(script.contains("target.value = raw;"), "the file replaces the textarea's value");
        String chooser = script.substring(script.indexOf("function fileChooser("),
                script.indexOf("function jsonField("));
        assertFalse(chooser.contains("fetch("), "nothing is sent until the form is");
        assertTrue(script.contains("...choosers]) c.disabled = on;"), "disabled while the form is sent");
        assertTrue(rule(style, ".action .file-note {").contains("var(--crit)"), "the refusal in the error colour");
    }

    @Test
    void aChosenFileThatIsNotUtf8IsReadAgainAsWindows1252AndSaidSo() {
        String chooser = chooser(file("console.js"));

        assertTrue(chooser.contains("if (encoding === \"UTF-8\" && text.includes(\"\\uFFFD\")) {"),
                "a replacement character: the bytes were not UTF-8");
        assertTrue(chooser.contains("read(\"windows-1252\");"), "as a spreadsheet of a decimal-comma locale saves CSV");
        assertTrue(chooser.contains("\"read as Windows-1252 (not UTF-8)\""), "said under the input, not refused");
    }

    @Test
    void theSameFileMayBeChosenAgainAndALateReadIsIgnored() {
        String chooser = chooser(file("console.js"));

        assertTrue(chooser.contains("file.value = \"\";"), "cleared after each read: choosing it again fires change");
        assertTrue(chooser.contains("const token = ++reads;"), "each read has its token");
        assertTrue(chooser.contains("if (token !== reads) return;"), "a read overtaken by a newer one is dropped");
        assertTrue(chooser.contains("if (file.disabled) {"), "a read ending while the form is sent is dropped");
        assertTrue(chooser.contains("\"the form was sent before the file was read: choose it again\""),
                "and said so");
    }

    @Test
    void anUneditedFileIsSentAsReadItsLineEndsKept() {
        String script = file("console.js");
        String chooser = chooser(script);

        assertTrue(chooser.contains("text: () => raw !== null && target.value === raw.replace(/\\r\\n?/g, \"\\n\") ? raw"
                + " : target.value,"), "the file's own text while the textarea still shows it, else the textarea");
        assertTrue(script.contains("inputs.set(f, { input, kind, text: chooser ? chooser.text : null, code });"),
                "the form keeps it");
        assertTrue(script.contains("object[property] = fileText ? fileText() : input.value;"), "and sends it");
    }

    private static String chooser(String script) {
        return script.substring(script.indexOf("function fileChooser("), script.indexOf("function jsonField("));
    }

    @Test
    void aQueryPropertyIsTheQueryEditorItsPanelsLanguageFetchedOncePerBootAndShared() {
        String script = file("console.js");
        String fetching = script.substring(script.indexOf("async function fetchLanguage("),
                script.indexOf("const MAX_FILE_BYTES"));

        assertTrue(script.contains("const QUERY_TYPE = \"text/x-query\";"), "contentMediaType: text/x-query");
        assertTrue(script.contains("const query = multiLine && definition.contentMediaType === QUERY_TYPE;"),
                "a string property of format textarea and that media type");
        assertTrue(script.contains("createEditor({ language: queryLanguage(), data: null, value: \"\", rows: 5,"),
                "five lines, no vocabulary until it arrives");
        assertTrue(script.contains("const id = definition[LANGUAGE];") && script.contains("const LANGUAGE = "
                + "\"x-language\";"), "the id its x-language names");
        assertTrue(script.contains("if (!languages.has(key)) {")
                && script.contains("languages.set(key, offered ? fetchLanguage(panelId, id)"),
                "one request per panel and id, a promise every editor shares");
        assertTrue(script.contains("if (boot !== languagesBoot) {"), "fetched again after a dev reload only");
        assertTrue(script.contains("query.editor.setData(data, note);"), "given to the editor once it arrives");
        assertTrue(fetching.contains("fetch(\"api/language/\" + encodeURIComponent(panelId)"),
                "to the console itself, never another origin");
        assertFalse(fetching.contains("X-Vidocq-Console-Token"), "a GET that only reads: no token");
        assertTrue(fetching.contains("\"no vocabulary: \" + response.status"), "a failed fetch says why");
    }

    @Test
    void aParametersPropertyIsAJsonEditorWhoseSchemaFollowsItsQueryAndItsTextIsSentAsTyped() {
        String script = file("console.js");

        assertTrue(script.contains("const PARAMETERS_OF = \"x-parameters-of\";"));
        assertTrue(script.contains(
                "const parameters = multiLine && !query && typeof definition[PARAMETERS_OF] === \"string\";"));
        assertTrue(script.contains("follow: (text, data) => editor.setData(queryLanguage().parameters(text, data))"),
                "its schema is the query's parameters()");
        assertTrue(script.contains(
                "onDraw: (text) => { for (const follow of query.followers) follow(text, query.data); }"),
                "computed again after each draw of the query, and when its vocabulary arrives");
        assertTrue(script.contains("wrap.append(code ? code.root : input);"), "the editor in place of the textarea");
        assertTrue(script.contains("if (code) code.setValue("), "a replay fills the query and its parameters");
        assertTrue(script.contains("for (const { code } of inputs.values()) if (code) code.disable(on);"),
                "disabled while the form is sent");
        assertTrue(script.contains("object[property] = fileText ? fileText() : input.value;"),
                "sent as typed: an id past 2^53 is never rounded");
    }

    @Test
    void aReplayColumnCellThatReplaysNoActionOfThePanelStaysText() {
        String script = file("console.js");

        assertTrue(script.contains("function replayButton(panelId, cell)"), "a replay is a button, or null");
        assertTrue(script.contains("tr.append(el(\"td\", /^\\d+$/.test(cell) ? \"n\" : null, cell));"),
                "a cell that is no replay is drawn as any other cell");
        assertTrue(script.contains("body.querySelector(\"button.replay\") ? [at.replay] : []"),
                "the header stays when no cell of the column is a replay");
        assertTrue(script.contains("blank.has(i) ? \"\" : column"), "and only then is it blank");
    }

    @Test
    void aJsonPropertyNamedProtoIsAnObjectKeyLikeAnyOther() {
        String script = file("console.js");

        long nullPrototypeObjects = script.lines().filter(line -> line.contains("= Object.create(null);")).count();
        assertEquals(3, nullPrototypeObjects,
                "skeleton(), valuesOf() and the request body: a bare {} would silently drop a \"__proto__\" key");
        assertTrue(script.contains("Object.hasOwn(properties, name)"), "a schema property read by its own name");
        assertTrue(script.contains("Object.hasOwn(object, property) ? object[property] : undefined"),
                "a form value read by its own name, never an inherited member such as constructor or toString");
    }
}
