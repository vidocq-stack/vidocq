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

import io.vidocq.runtime.config.keys.KeyCatalog;
import io.vidocq.runtime.config.keys.KeyDescriptions;
import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.devconsole.PanelAction;
import io.vidocq.runtime.spi.report.LaunchMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code config} panel's actions: {@code override} sets a key as a system property and asks the reload loop for
 * a swap, after checking the value against the type of the key; {@code reset} puts back what the launch gave. Their
 * table shows each key's type, an edit of its value in place and the keys the console overrode.
 */
class ConfigPanelOverrideTest {

    private static final String RELOAD_CONTENT = "0\n";
    private static final String DB_PASSWORD = "db-password-never-shown";

    @TempDir
    Path dir;

    private Path reloadFile;
    private final Properties properties = new Properties();
    private final ConfigOverrides overrides = new ConfigOverrides(() -> properties);

    private static final ConfigTypes TYPES = ConfigTypes.of(List.of(new KeyCatalog.Jar(KeyDescriptions.read("test",
            """
            format=1
            vidocq.http.port|type=int
            vidocq.devconsole.enabled|type=boolean
            """), KeyDescriptions.none())), Map.of("greeting.message", "string", "greeting.count", "int"));

    @BeforeEach
    void reloadFile() throws IOException {
        reloadFile = Files.createDirectories(dir.resolve("loop")).resolve(".vidocq-dev-reload");
        Files.writeString(reloadFile, RELOAD_CONTENT);
    }

    private ConfigPanel panel(Map<String, String> system) {
        Map<String, String> file = new LinkedHashMap<>();
        file.put("greeting.message", "Hello");
        file.put("db.url", "jdbc:postgresql://admin:pw@db/orders");
        file.put("db.password", DB_PASSWORD);
        file.put("vidocq.http.port", "8081");
        VidocqConfigImpl config = new VidocqConfigImpl(List.of(new ConfigPanelTest.Source("PropertiesFile", 100, file),
                new ConfigPanelTest.Source("SystemProperties", 400, system)));
        return ConfigPanel.of(config, LaunchMode.DEV, Optional::empty, TYPES, overrides,
                ReloadSignal.of(reloadFile.toString()));
    }

    private ConfigPanel panel() {
        return panel(Map.of());
    }

    private static PanelAction action(ConfigPanel panel, String id) {
        return panel.actions().stream().filter(action -> action.id().equals(id)).findFirst().orElseThrow();
    }

    private static PanelAction.ActionResult run(ConfigPanel panel, String id, Map<String, String> arguments) {
        PanelAction action = action(panel, id);
        for (PanelAction.Argument argument : action.arguments()) {
            assertTrue(argument.accepts(arguments.get(argument.name())), argument.name() + " refused by the console");
        }
        return action.call().apply(arguments);
    }

    private String reloadRequest() throws IOException {
        return Files.readString(reloadFile);
    }

    @Test
    void theDevPanelOffersOverrideAndReset() {
        ConfigPanel panel = panel();

        assertEquals(List.of("override", "reset"), panel.actions().stream().map(PanelAction::id).toList());
        assertEquals(List.of("key", "value"), action(panel, "override").arguments().stream()
                .map(PanelAction.Argument::name).toList());
        assertEquals(List.of("key"), action(panel, "reset").arguments().stream()
                .map(PanelAction.Argument::name).toList());
        assertEquals(2, PanelEntry.builtIn(panel, LaunchMode.DEV).actions().size());
    }

    @Test
    void theKeyArgumentTakesTheKeysAConfigurationHasAndNothingElse() {
        PanelAction.Argument key = action(panel(), "override").arguments().getFirst();

        for (String accepted : List.of("greeting.message", "%dev.vidocq.http.port", "vidocq.persistence.\"orders\".url",
                "vidocq.persistence.\"jdbc/my.unit\".url", "servers[0].host", "a-b_c.D9", "SINGLE")) {
            assertTrue(key.accepts(accepted), accepted);
        }
        for (String refused : List.of("", "a b", "a..b", ".a", "a.", "a.b\nc", "a.\"\".b", "%.a", "a[x]", "a=b")) {
            assertFalse(key.accepts(refused), refused);
        }
    }

    @Test
    void theValueArgumentTakesAnyTextUpToTheConsolesLimit() {
        PanelAction.Argument value = action(panel(), "override").arguments().get(1);

        assertTrue(value.accepts(""));
        assertTrue(value.accepts("jdbc:h2:mem:x;MODE=PostgreSQL\nsecond line"));
        assertTrue(value.accepts("x".repeat(200)));
        assertFalse(value.accepts("x".repeat(201)));
    }

    @Test
    void anOverrideSetsThePropertyAndAsksTheReloadLoopForASwap() throws IOException {
        PanelAction.ActionResult result = run(panel(), "override",
                Map.of("key", "greeting.message", "value", "Hi there"));

        assertFalse(result.error());
        assertEquals("greeting.message = Hi there: the application reloads", result.summary());
        assertEquals("Hi there", properties.getProperty("greeting.message"));
        assertTrue(overrides.contains("greeting.message"));
        assertTrue(reloadRequest().contains("\nswap config override greeting.message\nsessions keep\n"),
                reloadRequest());
    }

    @Test
    void aValueNotOfTheKeysTypeIsRefusedWithoutReload() throws IOException {
        PanelAction.ActionResult result = run(panel(), "override", Map.of("key", "greeting.count", "value", "abc"));

        assertTrue(result.error());
        assertEquals("not overridden: 'abc' is not an int", result.summary());
        assertNull(properties.getProperty("greeting.count"));
        assertFalse(overrides.contains("greeting.count"));
        assertEquals(RELOAD_CONTENT, reloadRequest(), "no reload asked for");
    }

    @Test
    void aSecretValueIsNeverWrittenBack() {
        ConfigPanel panel = panel();

        PanelAction.ActionResult set = run(panel, "override", Map.of("key", "db.password", "value", "n3w-s3cr3t"));
        PanelAction.ActionResult url = run(panel, "override",
                Map.of("key", "db.url", "value", "jdbc:postgresql://admin:t0p@db/orders"));

        assertEquals("db.password overridden: the application reloads", set.summary());
        assertEquals("db.url = jdbc:postgresql://***@db/orders: the application reloads", url.summary());
        assertEquals("n3w-s3cr3t", properties.getProperty("db.password"));
    }

    /**
     * The keys the launch mode and the configuration rest on: a profile that names {@code prod} or {@code test}, or a
     * configuration file of the developer's choice, would boot without the console, and nothing could reset them.
     * However the key is spelled: with a profile, quoted segments, indexes, in capitals.
     */
    @Test
    void theProfileAndTheConfigurationFilesAreRefusedHoweverTheyAreSpelled() throws IOException {
        ConfigPanel panel = panel();

        for (String key : List.of("vidocq.profile", "%dev.vidocq.profile", "mp.config.profile", "vidocq.config.file",
                "vidocq.config.dir", "\"vidocq.profile\"", "vidocq.profile[0]", "vidocq.\"devconsole\".enabled",
                "%test.\"vidocq.launch.mode\"", "VIDOCQ.PROFILE", "%dev.vidocq.dev.reload.file")) {
            PanelAction.ActionResult result = run(panel, "override", Map.of("key", key, "value", "prod"));
            assertTrue(result.error(), key);
            assertEquals("not overridden: " + key + " is one the dev launch or the console rests on",
                    result.summary());
        }
        assertTrue(properties.isEmpty());
        assertEquals(RELOAD_CONTENT, reloadRequest());
    }

    /** What the runtime cannot convert is refused before a reload: an empty or padded value of a typed key. */
    @Test
    void anEmptyOrPaddedValueOfATypedKeyIsRefusedWithoutReload() throws IOException {
        ConfigPanel panel = panel();

        assertEquals("not overridden: '' is empty: the key takes a value of type int",
                run(panel, "override", Map.of("key", "vidocq.http.port", "value", "")).summary());
        assertEquals("not overridden: ' 8080' has white space around it: the key takes a value of type int"
                + " without it", run(panel, "override", Map.of("key", "greeting.count", "value", " 8080")).summary());
        assertTrue(properties.isEmpty());
        assertEquals(RELOAD_CONTENT, reloadRequest());

        assertFalse(run(panel, "override", Map.of("key", "greeting.message", "value", " Hi ")).error());
        assertFalse(run(panel, "override", Map.of("key", "nobody.reads.this", "value", "")).error());
        assertEquals(" Hi ", properties.getProperty("greeting.message"));
        assertEquals("", properties.getProperty("nobody.reads.this"));
    }

    /** A key with an index or quotes names a secret as its plain key does: its value is never written back. */
    @Test
    void aSecretKeySpelledWithAnIndexOrQuotesIsStillASecret() {
        ConfigPanel panel = panel();

        assertEquals("app.api-key[0] overridden: the application reloads",
                run(panel, "override", Map.of("key", "app.api-key[0]", "value", "t0p-s3cr3t")).summary());
        assertEquals("\"db.password\" overridden: the application reloads",
                run(panel, "override", Map.of("key", "\"db.password\"", "value", "t0p-s3cr3t")).summary());
    }

    /** A secret list names no item of its value in a refusal. */
    @Test
    void aRefusedSecretListQuotesNoItem() {
        ConfigTypes typed = ConfigTypes.of(List.of(), Map.of("app.api-key", "list:int"));
        ConfigPanel panel = ConfigPanel.of(new VidocqConfigImpl(List.of()), LaunchMode.DEV, Optional::empty, typed,
                overrides, ReloadSignal.of(reloadFile.toString()));

        PanelAction.ActionResult result = run(panel, "override", Map.of("key", "app.api-key", "value", "1,s3cr3t"));

        assertEquals("not overridden: the value is not of type list:int", result.summary());
    }

    @Test
    void aRefusedSecretValueIsNotQuotedEither() {
        ConfigTypes typed = ConfigTypes.of(List.of(), Map.of("app.api-key", "int"));
        ConfigPanel panel = ConfigPanel.of(new VidocqConfigImpl(List.of()), LaunchMode.DEV, Optional::empty, typed,
                overrides, ReloadSignal.of(reloadFile.toString()));

        PanelAction.ActionResult result = run(panel, "override", Map.of("key", "app.api-key", "value", "s3cr3t"));

        assertEquals("not overridden: the value is not an int", result.summary());
    }

    @Test
    void withoutAReloadLoopTheOverrideIsRefused() {
        ConfigPanel panel = ConfigPanel.of(new VidocqConfigImpl(List.of()), LaunchMode.DEV, Optional::empty, TYPES,
                overrides, ReloadSignal.of(null));

        PanelAction.ActionResult result = run(panel, "override", Map.of("key", "greeting.message", "value", "Hi"));

        assertTrue(result.error());
        assertEquals("not overridden: no reload loop in this launch, the value would apply at the next start only;"
                + " run the application with vidocq:dev", result.summary());
        assertNull(properties.getProperty("greeting.message"));
    }

    @Test
    void theKeysTheDevLaunchAndTheConsoleRestOnAreRefused() {
        ConfigPanel panel = panel();

        for (String key : List.of("vidocq.devconsole.enabled", "vidocq.launch.mode", "vidocq.dev.reload.file",
                "vidocq.app.path", "java.home", "jdk.module.main", "%dev.vidocq.devconsole.port")) {
            PanelAction.ActionResult result = run(panel, "override", Map.of("key", key, "value", "x"));
            assertTrue(result.error(), key);
            assertTrue(result.summary().startsWith("not overridden: " + key + " is one the dev launch or the console"
                    + " rests on"), result.summary());
        }
        assertTrue(properties.isEmpty());
    }

    /**
     * A quoted segment takes any character but an ASCII control: a NEL, a Unicode line or paragraph separator, a C1
     * control or an invisible formatting character would reach the request file and the log of the reload loop.
     */
    @Test
    void aKeyWithALineSeparatorAControlOrAFormatCharacterIsRefusedWithoutReload() throws IOException {
        ConfigPanel panel = panel();

        for (String key : List.of("a.\"b\u0085c\"", "a.\"b\u2028c\"", "a.\"b\u2029c\"", "a.\"b\u009B2Jc\"",
                "a.\"b\u202Ec\"", "a.\"b\u200Bc\"")) {
            PanelAction.ActionResult result = action(panel, "override").call()
                    .apply(Map.of("key", key, "value", "x"));
            assertTrue(result.error(), key);
            assertEquals("not overridden: the key holds a control, format or line separator character",
                    result.summary());
        }
        assertTrue(properties.isEmpty());
        assertEquals(RELOAD_CONTENT, reloadRequest());
    }

    @Test
    void aSwapThatCannotBeAskedForPutsThePropertyBack() throws IOException {
        Files.delete(reloadFile);
        Files.delete(reloadFile.getParent());
        properties.setProperty("greeting.message", "launch");

        PanelAction.ActionResult result = run(panel(), "override", Map.of("key", "greeting.message", "value", "Hi"));

        assertTrue(result.error());
        assertEquals("not overridden: the reload could not be asked for (java.nio.file.NoSuchFileException)",
                result.summary());
        assertEquals("launch", properties.getProperty("greeting.message"));
        assertFalse(overrides.contains("greeting.message"));
    }

    @Test
    void aResetPutsBackTheLaunchsValueAndReloads() throws IOException {
        properties.setProperty("vidocq.http.port", "8081");
        ConfigPanel panel = panel();
        run(panel, "override", Map.of("key", "vidocq.http.port", "value", "9090"));

        PanelAction.ActionResult result = run(panel, "reset", Map.of("key", "vidocq.http.port"));

        assertFalse(result.error());
        assertEquals("vidocq.http.port reset: the application reloads", result.summary());
        assertEquals("8081", properties.getProperty("vidocq.http.port"));
        assertFalse(overrides.contains("vidocq.http.port"));
        assertTrue(reloadRequest().contains("\nswap config reset vidocq.http.port\n"), reloadRequest());
    }

    @Test
    void aResetOfAKeyNotOverriddenIsRefused() throws IOException {
        PanelAction.ActionResult result = run(panel(), "reset", Map.of("key", "greeting.message"));

        assertTrue(result.error());
        assertEquals("not reset: greeting.message is not overridden in the console", result.summary());
        assertEquals(RELOAD_CONTENT, reloadRequest());
    }

    @Test
    void aResetWithoutAReloadLoopIsRefused() {
        overrides.set("greeting.message", "Hi");
        ConfigPanel panel = ConfigPanel.of(new VidocqConfigImpl(List.of()), LaunchMode.DEV, Optional::empty, TYPES,
                overrides, ReloadSignal.of(null));

        PanelAction.ActionResult result = run(panel, "reset", Map.of("key", "greeting.message"));

        assertTrue(result.error());
        assertTrue(overrides.contains("greeting.message"));
    }

    @Test
    void aResetWhoseSwapCannotBeAskedForSaysTheValueWaitsForTheNextReload() throws IOException {
        overrides.set("greeting.message", "Hi");
        Files.delete(reloadFile);
        Files.delete(reloadFile.getParent());

        PanelAction.ActionResult result = run(panel(), "reset", Map.of("key", "greeting.message"));

        assertTrue(result.error());
        assertEquals("greeting.message reset, but the reload could not be asked for"
                + " (java.nio.file.NoSuchFileException): it applies at the next reload", result.summary());
        assertNull(properties.getProperty("greeting.message"));
    }

    /**
     * The labels the page shows: the override's is the line that sets a key the table does not list, the reset's
     * the name of the button that resets one row.
     */
    @Test
    void theActionsAreLabelledForTheRowsThatReachThem() {
        ConfigPanel panel = panel();

        assertEquals("Set another key", action(panel, "override").label());
        assertEquals("Reset to the launch value", action(panel, "reset").label());
    }

    @Test
    void theTableGivesEachKeyItsTypeAndAnEditOfItsValue() {
        assertEquals(List.of("key", "value", "type", "edit", "status", "source", "ordinal"),
                List.copyOf(ConfigPanel.COLUMNS));
        assertEquals(List.of("vidocq.http.port", "8081", "int", "override {\"key\":\"vidocq.http.port\",\"value\":"
                + "\"8081\",\"$edit\":\"value\",\"$shape\":{\"value\":{\"type\":\"integer\"}},\"$undo\":\"reset\"}",
                "report not written yet", "PropertiesFile", "100"), ConfigPanelTest.rows(table(panel())).stream()
                .filter(row -> row.getFirst().equals("vidocq.http.port")).findFirst().orElseThrow());

        Map<String, List<String>> rows = rowsByKey(panel(), "type", "edit");
        assertEquals("string", rows.get("greeting.message").get(0));
        assertEquals("override {\"key\":\"greeting.message\",\"value\":\"Hello\",\"$edit\":\"value\","
                + "\"$undo\":\"reset\"}", rows.get("greeting.message").get(1), "no shape: a text field");
        assertEquals("", rows.get("db.url").get(0), "no type known");
    }

    @Test
    void anEditNeverCarriesASecretNorAValueShownWithoutItsCredentials() {
        Map<String, List<String>> rows = rowsByKey(panel(), "edit");

        assertEquals("override {\"key\":\"db.password\",\"value\":\"***\",\"$edit\":\"value\",\"$undo\":\"reset\"}",
                rows.get("db.password").getFirst());
        assertEquals("override {\"key\":\"db.url\",\"value\":\"***\",\"$edit\":\"value\",\"$undo\":\"reset\"}",
                rows.get("db.url").getFirst(), "the user types the whole URL again");
    }

    /** The server decides per row: a key the override refuses offers no edit, so the page shows no button. */
    @Test
    void aKeyTheOverrideRefusesOffersNoEdit() {
        Map<String, List<String>> rows = rowsByKey(panel(Map.of("vidocq.app.layer", "boot", "vidocq.app.module",
                "app", "vidocq.devconsole.port", "0", "vidocq.profile", "dev")), "edit");

        for (String key : List.of("vidocq.app.layer", "vidocq.app.module", "vidocq.devconsole.port",
                "vidocq.profile")) {
            assertEquals(List.of(""), rows.get(key), key);
            assertTrue(run(panel(), "override", Map.of("key", key, "value", "x")).error(), "refused: " + key);
        }
        assertFalse(rows.get("vidocq.http.port").getFirst().isEmpty());
    }

    /** Only a key the console overrode can be reset: its edit says it changed, which shows the reset button. */
    @Test
    void anOverriddenKeyIsMarkedChangedForItsReset() {
        overrides.set("greeting.count", "7");

        Map<String, List<String>> rows = rowsByKey(panel(Map.of("greeting.count", "7")), "edit");

        assertEquals("override {\"key\":\"greeting.count\",\"value\":\"7\",\"$edit\":\"value\",\"$shape\":{\"value\":"
                + "{\"type\":\"integer\"}},\"$undo\":\"reset\",\"$changed\":true}",
                rows.get("greeting.count").getFirst());
        assertFalse(rows.get("greeting.message").getFirst().contains("$changed"), "not overridden");
    }

    @Test
    void anOverriddenKeyIsListedAndSaysSoEvenWhenNoFileHasIt() {
        overrides.set("greeting.count", "7");

        Map<String, List<String>> rows = rowsByKey(panel(Map.of("greeting.count", "7")), "source", "ordinal", "value",
                "status", "type");

        assertEquals(List.of("SystemProperties", "400", "7", "overridden in the console", "int"),
                rows.get("greeting.count"));
    }

    @Test
    void theBootFactsNameTheOverridesAndHowLongTheyLast() {
        assertEquals(List.of("none; an override lasts until vidocq:dev starts a new JVM, on a change of the"
                + " dependencies or with vidocq.dev.hotReload=false"), facts(panel()).get("overrides"));

        overrides.set("greeting.message", "Hi");
        overrides.set("db.password", "x");

        assertEquals(List.of("db.password, greeting.message; until vidocq:dev starts a new JVM, on a change of the"
                + " dependencies or with vidocq.dev.hotReload=false"), facts(panel()).get("overrides"));
    }

    @Test
    void outsideADevLaunchTheTableHasNoEditAndTheFactsNoOverrides() {
        ConfigPanel panel = ConfigPanel.of(new VidocqConfigImpl(List.of(new ConfigPanelTest.Source("PropertiesFile", 100,
                        Map.of("vidocq.http.port", "8081")))), LaunchMode.TEST, Optional::empty, TYPES, overrides,
                ReloadSignal.of(reloadFile.toString()));

        Map<String, Object> table = table(panel);

        assertEquals(List.of("key", "value", "type", "status", "source", "ordinal"), table.get("columns"));
        assertFalse(facts(panel).containsKey("overrides"));
    }

    /** The cells under {@code columns} of each row of the table, by its key. */
    private static Map<String, List<String>> rowsByKey(ConfigPanel panel, String... columns) {
        Map<String, Object> table = table(panel);
        List<List<String>> keys = ConfigPanelTest.cells(table, "key");
        List<List<String>> named = ConfigPanelTest.cells(table, columns);
        Map<String, List<String>> byKey = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            byKey.put(keys.get(i).getFirst(), named.get(i));
        }
        return byKey;
    }

    private static Map<String, List<String>> facts(ConfigPanel panel) {
        return ConfigPanelTest.facts(ConfigPanelTest.contributed(panel));
    }

    private static Map<String, Object> table(ConfigPanel panel) {
        return ConfigPanelTest.table(ConfigPanelTest.sampled(panel), "keys");
    }
}
