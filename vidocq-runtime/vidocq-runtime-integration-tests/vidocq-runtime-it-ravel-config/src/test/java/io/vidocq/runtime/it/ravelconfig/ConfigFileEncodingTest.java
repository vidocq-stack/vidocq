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
import io.vidocq.runtime.core.config.PropertiesFileConfigSource;
import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.config.VidocqConfig;
import jakarta.enterprise.inject.spi.CDI;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * BUG-20261209-140 and BUG-20261209-141 (Vidocq/vidocq#1005): the files of the application, written in UTF-8 as the
 * project is, read as written, without Ravel and with it, through {@link VidocqConfig} and {@code @ConfigProperty}.
 */
class ConfigFileEncodingTest {

    private static final String CHEF = "Sébastien € 😀";
    private static final String CITY = "Besançon";
    private static final String PASTRY = "Crème brûlée";

    @Test
    void theFilesOfTheApplicationReadAsWrittenWithoutRavel() {
        VidocqConfig nativeSources = new VidocqConfigImpl(List.of(new PropertiesFileConfigSource()));

        assertEquals(CHEF, nativeSources.getValue("shop.chef").orElseThrow(), "vidocq.properties");
        assertEquals(CITY, nativeSources.getValue("shop.city").orElseThrow(), "application.properties");
    }

    @Test
    void theFilesOfTheApplicationReadAsWrittenWithRavel() {
        VidocqBootstrap bootstrap = VidocqBootstrap.create().configure().start();
        try {
            MenuService menu = CDI.current().select(MenuService.class).get();
            assertEquals(CHEF, menu.chef(), "@ConfigProperty, vidocq.properties");
            assertEquals(CITY, menu.city(), "@ConfigProperty, application.properties");
            assertEquals(PASTRY, menu.pastry(), "@ConfigProperty, META-INF/microprofile-config.properties");

            VidocqConfig onRavel = new VidocqConfigImpl();
            assertEquals(CHEF, onRavel.getValue("shop.chef").orElseThrow(), "VidocqConfig on Ravel, vidocq.properties");
            assertEquals(CITY, onRavel.getValue("shop.city").orElseThrow(),
                    "VidocqConfig on Ravel, application.properties");
            assertEquals(PASTRY, onRavel.getValue("shop.pastry").orElseThrow(),
                    "VidocqConfig on Ravel, microprofile-config.properties");
        } finally {
            bootstrap.shutdown();
        }
    }
}
