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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.runtime.spi.config.LayerConfigRelease;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The runtime reads its configuration through the MicroProfile Config API and brings no implementation: the
 * extension of one does ({@code config-ravel} for Ravel), with what only an implementation can do.
 */
@DisplayName("the MicroProfile Config implementation comes from an extension")
class ConfigImplementationTest {

    @Test
    @DisplayName("without an implementation, the failure names the extension to add")
    void withoutAnImplementationTheFailureNamesTheExtensionToAdd() {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> VidocqConfigImpl.resolver(() -> {
            throw new IllegalStateException("No ConfigProviderResolver implementation found!");
        }));

        assertEquals(
                "No MicroProfile Config implementation: Vidocq reads its configuration through MicroProfile Config."
                        + " Add the config-ravel extension (vidocq extension add config-ravel),"
                        + " or the extension of another implementation",
                failure.getMessage());
        assertEquals("No ConfigProviderResolver implementation found!", failure.getCause().getMessage());
    }

    @Test
    @DisplayName("the implementation found is the one the configuration is read through")
    void theImplementationFoundIsReturned() {
        ConfigProviderResolver found = ConfigProviderResolver.instance();

        assertSame(found, VidocqConfigImpl.resolver(() -> found));
    }

    @Test
    @DisplayName("the release of a stopped application is the one of the implementation's extension")
    void theReleaseOfTheExtensionIsCalledWithTheLayer() {
        ClassLoader layer = new URLClassLoader(new URL[0], getClass().getClassLoader());
        List<ClassLoader> released = new ArrayList<>();
        LayerConfigRelease first = released::add;
        LayerConfigRelease second = released::add;

        VidocqConfigImpl.release(layer, List.of(first, second));

        assertEquals(List.of(layer, layer), released);
    }

    @Test
    @DisplayName("an extension that releases leaves nothing to the standard release")
    void anExtensionThatReleasesLeavesTheRegistryToIt() {
        ClassLoader layer = new URLClassLoader(new URL[0], getClass().getClassLoader());
        ConfigProviderResolver resolver = ConfigProviderResolver.instance();
        Config registered = resolver.getConfig(layer);
        try {
            VidocqConfigImpl.release(layer, List.of(_ -> { }));

            assertSame(registered, resolver.getConfig(layer), "the runtime released a configuration itself");
        } finally {
            resolver.releaseConfig(registered);
        }
    }

    @Test
    @DisplayName("without such an extension, the configuration of the application's class loader is released")
    void withoutAnExtensionTheConfigurationOfTheLayerIsReleased() {
        ClassLoader layer = new URLClassLoader(new URL[0], getClass().getClassLoader());
        ConfigProviderResolver resolver = ConfigProviderResolver.instance();
        Config registered = resolver.getConfig(layer);

        VidocqConfigImpl.release(layer, List.of());

        Config after = resolver.getConfig(layer);
        try {
            assertNotSame(registered, after, "the registry still held the configuration of the stopped application");
        } finally {
            resolver.releaseConfig(after);
        }
    }

    @Test
    @DisplayName("a release without a class loader does nothing")
    void aReleaseWithoutAClassLoaderDoesNothing() {
        List<ClassLoader> released = new ArrayList<>();

        VidocqConfigImpl.release(null, List.of(released::add));

        assertTrue(released.isEmpty());
    }
}
