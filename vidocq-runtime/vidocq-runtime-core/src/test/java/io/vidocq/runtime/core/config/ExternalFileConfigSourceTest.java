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
package io.vidocq.runtime.core.config;

import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The file {@code vidocq run --config} names, {@code vidocq.config.file} (BUG-20261205-20). */
class ExternalFileConfigSourceTest {

    private static final String CONFIG_FILE = "vidocq.config.file";
    private static final String CONFIG_DIR = "vidocq.config.dir";

    @TempDir
    Path dir;

    @AfterEach
    void clearProperties() {
        System.clearProperty(CONFIG_FILE);
        System.clearProperty(CONFIG_DIR);
    }

    @Test
    void theNamedFileIsReadWhateverItsNameAndInsteadOfTheOneOfTheDirectory() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "shop.name=directory\nshop.other=directory\n");
        Path file = Files.writeString(dir.resolve("staging.properties"), "shop.name=file\n");
        System.setProperty(CONFIG_DIR, dir.toString());
        System.setProperty(CONFIG_FILE, file.toString());

        ExternalFileConfigSource source = new ExternalFileConfigSource();

        assertEquals("file", source.getValue("shop.name"));
        assertNull(source.getValue("shop.other"));
        assertEquals("ExternalFile(" + file + ")", source.getName());
        assertEquals(250, source.getOrdinal());
    }

    @Test
    void aBlankNameIsNotSet() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "shop.name=directory\n");
        System.setProperty(CONFIG_DIR, dir.toString());
        System.setProperty(CONFIG_FILE, " ");

        assertEquals("directory", new ExternalFileConfigSource().getValue("shop.name"));
    }

    /**
     * What an application started in {@code dir} reads, for a tool in another directory: {@code conf/} and the relative
     * names are resolved from {@code dir}, as the application resolves them (BUG-20261205-93).
     */
    @Test
    void theSourceOfAnApplicationStartedInAnotherDirectory() throws IOException {
        Path conf = Files.createDirectories(dir.resolve("conf"));
        Files.writeString(conf.resolve("vidocq.properties"), "shop.name=conf\n");
        Path settings = Files.createDirectories(dir.resolve("settings"));
        Files.writeString(settings.resolve("vidocq.properties"), "shop.name=settings\n");
        Files.writeString(dir.resolve("staging.properties"), "shop.name=staging\n");

        assertEquals("conf", ExternalFileConfigSource.asApplicationReads(key -> null, dir).getValue("shop.name"));
        assertEquals("settings", ExternalFileConfigSource.asApplicationReads(
                key -> CONFIG_DIR.equals(key) ? "settings" : null, dir).getValue("shop.name"));
        assertEquals("staging", ExternalFileConfigSource.asApplicationReads(
                key -> CONFIG_FILE.equals(key) ? "staging.properties" : null, dir).getValue("shop.name"));
        assertNull(ExternalFileConfigSource.asApplicationReads(key -> null, dir.resolve("settings/none"))
                .getValue("shop.name"));
    }

    /** BUG-20261209-140 (Vidocq/vidocq#1005): the file is read as UTF-8, the encoding of the project. */
    @Test
    void theFileIsReadAsUtf8() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "greeting.name=Sébastien € 😀\n",
                StandardCharsets.UTF_8);
        assertEquals("Sébastien € 😀", readFromDirectory());
    }

    /** A file written for the old rule, in ISO-8859-1, is not valid UTF-8 and keeps its meaning. */
    @Test
    void aFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "greeting.name=Sébastien\n",
                StandardCharsets.ISO_8859_1);
        assertEquals("Sébastien", readFromDirectory());
    }

    private String readFromDirectory() {
        return ExternalFileConfigSource.asApplicationReads(key -> CONFIG_DIR.equals(key) ? dir.toString() : null, dir)
                .getValue("greeting.name");
    }

    /** An application started without the file it was given would run on other settings. */
    @Test
    void aNamedFileThatDoesNotExistStopsTheStart() {
        Path missing = dir.resolve("missing.properties");
        System.setProperty(CONFIG_FILE, missing.toString());
        VidocqBootstrap bootstrap = VidocqBootstrap.create();

        IllegalStateException refused = assertThrows(IllegalStateException.class, bootstrap::configure);

        assertTrue(refused.getMessage().contains(CONFIG_FILE) && refused.getMessage().contains(missing.toString()),
                refused.getMessage());
    }
}
