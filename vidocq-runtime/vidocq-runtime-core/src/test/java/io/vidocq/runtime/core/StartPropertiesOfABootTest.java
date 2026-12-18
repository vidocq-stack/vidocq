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
package io.vidocq.runtime.core;

import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.StartProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The properties a boot is given ({@code @VidocqTest(properties)}) are its configuration, and end with it. */
class StartPropertiesOfABootTest {

    private static final String KEY = "vidocq.test.bootprops.key";

    private final AtomicReference<String> seen = new AtomicReference<>();
    private final AtomicReference<Optional<String>> profile = new AtomicReference<>();

    @AfterEach
    void cleanup() {
        StartProperties.clear();
    }

    @Test
    void theExtensionsReadThePropertiesOfTheStart() {
        VidocqBootstrap bootstrap = bootstrap(false).properties(Map.of(KEY, "start")).configure().start();
        try {
            assertEquals("start", seen.get());
        } finally {
            bootstrap.shutdown();
        }
    }

    @Test
    void theStartPropertiesAreGoneAfterShutdown() {
        VidocqBootstrap bootstrap = bootstrap(false).properties(Map.of(KEY, "start")).configure().start();

        bootstrap.shutdown();

        assertTrue(StartProperties.current().isEmpty());
    }

    @Test
    void theStartPropertiesAreGoneAfterAFailedBoot() {
        VidocqBootstrap bootstrap = bootstrap(true).properties(Map.of(KEY, "start")).configure();

        assertThrows(RuntimeException.class, bootstrap::start);

        assertTrue(StartProperties.current().isEmpty());
    }

    @Test
    void theStartPropertiesAreGoneAfterAFailedConfiguration() {
        VidocqBootstrap bootstrap = VidocqBootstrap.create().banner(BannerMode.OFF)
                .extensions(List.of(new Probe(false) {
                    @Override
                    public void configure(io.vidocq.runtime.spi.config.VidocqConfig configuration) {
                        throw new IllegalStateException("probe refuses its configuration");
                    }
                }))
                .properties(Map.of(KEY, "start"));

        assertThrows(IllegalStateException.class, bootstrap::configure);

        assertTrue(StartProperties.current().isEmpty());
    }

    /** {@code @VidocqTest(properties = "vidocq.profile=test")}: the start properties name the profile too. */
    @Test
    void aProfileOfTheStartPropertiesIsActive() {
        // MicroProfile Config reads the profile once, when it builds a configuration, and keeps one configuration
        // per class loader: a test of this JVM that left one behind would give this boot its profile, none.
        VidocqConfigImpl.release(Thread.currentThread().getContextClassLoader());
        VidocqBootstrap bootstrap = bootstrap(false)
                .properties(Map.of("vidocq.profile", "test", KEY, "plain", "%test." + KEY, "profiled"))
                .configure().start();
        try {
            assertEquals("profiled", seen.get());
            assertEquals(Optional.of("test"), profile.get());
        } finally {
            bootstrap.shutdown();
        }
    }

    private VidocqBootstrap bootstrap(boolean fail) {
        return VidocqBootstrap.create().banner(BannerMode.OFF).extensions(List.of(new Probe(fail)));
    }

    private class Probe implements VidocqExtension {

        private final boolean fail;

        Probe(boolean fail) {
            this.fail = fail;
        }

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public Set<String> configKeys() {
            return Set.of();
        }

        @Override
        public void onStart(ExtensionContext context) {
            seen.set(context.config().getValue(KEY, String.class).orElse(null));
            profile.set(context.config().activeProfile());
            if (fail) {
                throw new IllegalStateException("probe refuses to start");
            }
        }
    }
}
