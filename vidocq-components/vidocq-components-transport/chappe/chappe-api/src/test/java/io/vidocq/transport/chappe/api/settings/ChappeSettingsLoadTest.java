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
package io.vidocq.transport.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChappeSettings#load()}: the system properties {@code chappe.*}, then the variables {@code CHAPPE_*}, then
 * the {@code chappe.properties} of the working directory, then the one of the class path.
 */
class ChappeSettingsLoadTest {

    private static final String KEY = "http.port";

    @TempDir
    Path workingDir;

    @TempDir
    Path classPath;

    private final Map<String, String> system = new HashMap<>();
    private final Map<String, String> environment = new HashMap<>();

    @Test
    void nothingSetIsNoValue() throws IOException {
        ChappeSettings settings = load();

        assertEquals(Optional.empty(), settings.value(KEY));
        assertEquals(Set.of(), settings.keys());
    }

    @Test
    void eachSourceWinsOverTheOnesBelowIt() throws IOException {
        Files.writeString(classPath.resolve("chappe.properties"), "http.port=1\n");
        assertEquals(Optional.of("1"), load().value(KEY), "the class path alone");

        Files.writeString(workingDir.resolve("chappe.properties"), "http.port=2\n");
        assertEquals(Optional.of("2"), load().value(KEY), "the working directory wins over the class path");

        environment.put("CHAPPE_HTTP_PORT", "3");
        assertEquals(Optional.of("3"), load().value(KEY), "a variable wins over both files");

        system.put("chappe.http.port", "4");
        assertEquals(Optional.of("4"), load().value(KEY), "a system property wins over everything");
    }

    @Test
    void aKeyFallsThroughToTheSourceThatSetsIt() throws IOException {
        Files.writeString(classPath.resolve("chappe.properties"), "http.host=127.0.0.1\ntls.cert=cert.pem\n");
        Files.writeString(workingDir.resolve("chappe.properties"), "tls.cert=conf/cert.pem\n");
        system.put("chappe.http.port", "9090");

        ChappeSettings settings = load();

        assertEquals(Optional.of("127.0.0.1"), settings.value("http.host"));
        assertEquals(Optional.of("conf/cert.pem"), settings.value("tls.cert"));
        assertEquals(Optional.of("9090"), settings.value(KEY));
    }

    /** The three names MicroProfile Config tries for a key, here {@code chappe.listener.admin-api.port}. */
    @Test
    void aVariableIsFoundUnderTheNamesMicroProfileConfigTries() throws IOException {
        String key = "listener.admin-api.port";

        environment.put("CHAPPE_LISTENER_ADMIN_API_PORT", "upper");
        assertEquals(Optional.of("upper"), load().value(key));
        environment.put("chappe_listener_admin_api_port", "sanitized");
        assertEquals(Optional.of("sanitized"), load().value(key));
        environment.put("chappe.listener.admin-api.port", "exact");
        assertEquals(Optional.of("exact"), load().value(key));
    }

    @Test
    void aSystemPropertyOrAVariableWithoutThePrefixIsNotASetting() throws IOException {
        system.put("http.port", "1");
        system.put("chappe.", "2");
        environment.put("HTTP_PORT", "3");

        assertEquals(Optional.empty(), load().value(KEY));
        assertEquals(Set.of(), load().keys());
    }

    /** The environment cannot list its keys: the known ones are found by name. */
    @Test
    void theKeysAreThoseOfTheSystemPropertiesAndOfTheFiles() throws IOException {
        Files.writeString(classPath.resolve("chappe.properties"), "http.mount.ui.path=/\n");
        Files.writeString(workingDir.resolve("chappe.properties"), "http.mount.ui.type=static\n");
        system.put("chappe.tls.cert", "cert.pem");
        system.put("java.home", "/opt/java");
        environment.put("CHAPPE_TLS_KEY", "key.pem");

        assertEquals(Set.of("tls.cert", "http.mount.ui.type", "http.mount.ui.path"), load().keys());
    }

    @Test
    void aKeyIsNamedAsTheFileWritesIt() throws IOException {
        assertEquals("tls.cert", load().name("tls.cert"));
    }

    /** Which of a key and its alias: the one the source of highest priority sets, the key within one source. */
    @Test
    void theAliasOfAHigherSourceWinsOverTheKeyOfALowerOne() throws IOException {
        String key = "listener.default.port";
        assertEquals(KEY, load().preferred(key, KEY), "neither is set: the alias, which then has no value");

        Files.writeString(workingDir.resolve("chappe.properties"), "listener.default.port=8081\nhttp.port=8082\n");
        assertEquals(key, load().preferred(key, KEY), "one source sets both: the key");

        system.put("chappe.http.port", "9090");
        assertEquals(KEY, load().preferred(key, KEY), "the alias of the system properties");

        system.put("chappe.listener.default.port", "9091");
        assertEquals(key, load().preferred(key, KEY), "the system properties set both: the key");
    }

    /** A blank value is not set: it does not make its key the one to read. */
    @Test
    void aBlankKeyIsNotPreferredOverItsAlias() throws IOException {
        String key = "listener.default.port";
        Files.writeString(workingDir.resolve("chappe.properties"), "listener.default.port=\nhttp.port=8082\n");
        assertEquals(KEY, load().preferred(key, KEY), "one source, the key blank: the alias");

        system.put("chappe.listener.default.port", " ");
        assertEquals(KEY, load().preferred(key, KEY), "the key blank in a higher source too: still the alias");
    }

    @Test
    void aFileIsReadAsUtf8AndAsIso88591WhenItIsNotUtf8() throws IOException {
        Files.writeString(
                workingDir.resolve("chappe.properties"),
                "http.mount.ui.index=accueil-é€.html\n",
                StandardCharsets.UTF_8);
        assertEquals(Optional.of("accueil-é€.html"), load().value("http.mount.ui.index"));

        Files.writeString(
                workingDir.resolve("chappe.properties"),
                "http.mount.ui.index=accueil-é.html\n",
                StandardCharsets.ISO_8859_1);
        assertEquals(Optional.of("accueil-é.html"), load().value("http.mount.ui.index"));
    }

    /** The loader of the application reads this JVM: a real system property reaches it. */
    @Test
    void loadReadsTheSystemPropertiesOfTheJvm() {
        String key = "test.load." + System.nanoTime();
        System.setProperty("chappe." + key, "from the JVM");
        try {
            ChappeSettings settings = ChappeSettings.load();

            assertEquals(Optional.of("from the JVM"), settings.value(key));
            assertTrue(settings.keys().contains(key), settings.keys()::toString);
        } finally {
            System.clearProperty("chappe." + key);
        }
    }

    private ChappeSettings load() throws IOException {
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {classPath.toUri().toURL()}, null)) {
            return StandaloneSettings.load(system, environment::get, workingDir, loader);
        }
    }
}
