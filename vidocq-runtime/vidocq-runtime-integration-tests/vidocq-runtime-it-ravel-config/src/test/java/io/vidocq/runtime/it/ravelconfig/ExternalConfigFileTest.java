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
package io.vidocq.runtime.it.ravelconfig;

import io.vidocq.runtime.core.VidocqBootstrap;
import io.vidocq.runtime.core.config.EnvConfigSource;
import io.vidocq.runtime.core.config.ExternalFileConfigSource;
import io.vidocq.runtime.core.config.PropertiesFileConfigSource;
import io.vidocq.runtime.core.config.SystemPropertiesConfigSource;
import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.config.VidocqConfig;
import jakarta.enterprise.inject.spi.CDI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * BUG-20261204-30: the external {@code vidocq.properties} of a deployment overrides the one of the application with
 * Ravel present, through Vidocq's configuration and through MicroProfile Config, as it does without Ravel.
 */
class ExternalConfigFileTest {

    private static final String CONFIG_DIR = "vidocq.config.dir";
    private static final String CONFIG_FILE = "vidocq.config.file";
    private static final String SHOP_NAME = "shop.name";

    @TempDir
    Path dir;

    @BeforeEach
    void nameTheDirectory() {
        System.setProperty(CONFIG_DIR, dir.toString());
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty(CONFIG_DIR);
        System.clearProperty(CONFIG_FILE);
        System.clearProperty(SHOP_NAME);
    }

    @Test
    void theExternalFileWinsOverTheFilesOfTheApplication() throws IOException {
        external("shop.name=From outside");
        assertShopName("From outside");
    }

    /** {@code vidocq run --config}: a file of any name (BUG-20261205-20). */
    @Test
    void theFileNamedByItselfWinsOverTheOneOfTheDirectory() throws IOException {
        external("shop.name=From the directory");
        System.setProperty(CONFIG_FILE,
                Files.writeString(dir.resolve("staging.properties"), "shop.name=From --config").toString());
        assertShopName("From --config");
    }

    @Test
    void aSystemPropertyWinsOverTheExternalFile() throws IOException {
        external("shop.name=From outside");
        System.setProperty(SHOP_NAME, "From -D");
        assertShopName("From -D");
    }

    @Test
    void theExternalFileNamesTheProfile() throws IOException {
        external("vidocq.profile=dev");
        assertShopName("GaufreStack Dev");
    }

    /** BUG-20261209-140 (Vidocq/vidocq#1005): the external file is read as UTF-8, the encoding of the project. */
    @Test
    void theExternalFileIsReadAsUtf8() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "shop.name=Sébastien € 😀",
                StandardCharsets.UTF_8);
        assertShopName("Sébastien € 😀");
    }

    /** A file written for the old rule, in ISO-8859-1, is not valid UTF-8 and keeps its meaning. */
    @Test
    void anExternalFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), "shop.name=Sébastien", StandardCharsets.ISO_8859_1);
        assertShopName("Sébastien");
    }

    private void external(String content) throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), content);
    }

    /** The injected value, Vidocq's configuration over Ravel and over the native sources all give {@code expected}. */
    private static void assertShopName(String expected) {
        VidocqConfig nativeSources = new VidocqConfigImpl(List.of(new SystemPropertiesConfigSource(),
                new EnvConfigSource(), new ExternalFileConfigSource(), new PropertiesFileConfigSource()));
        assertEquals(expected, nativeSources.getValue(SHOP_NAME).orElseThrow(), "native sources");

        VidocqBootstrap bootstrap = VidocqBootstrap.create().configure().start();
        try {
            assertEquals(expected, CDI.current().select(MenuService.class).get().shopName(), "@ConfigProperty");
            assertEquals(expected, new VidocqConfigImpl().getValue(SHOP_NAME).orElseThrow(), "VidocqConfig on Ravel");
        } finally {
            bootstrap.shutdown();
        }
    }
}
