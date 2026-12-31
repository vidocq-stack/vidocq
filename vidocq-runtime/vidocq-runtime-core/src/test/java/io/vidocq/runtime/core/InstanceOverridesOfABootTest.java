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

import io.vidocq.runtime.spi.config.StartProperties;
import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A boot lets a test put an instance behind the client proxies of a bean only when its start properties say
 * {@code vauban.instance-overrides=true}, as the in-process {@code @VidocqTest} does: a deployed application, which
 * has no such property, never does.
 *
 * <p>{@code override(null, ...)} tells the two apart without a bean: off, the container refuses any override first
 * ({@code IllegalStateException}); on, it then refuses {@code null} as no bean of its own
 * ({@code IllegalArgumentException}).</p>
 */
class InstanceOverridesOfABootTest {

    @AfterEach
    void cleanup() {
        StartProperties.clear();
    }

    @Test
    void aBootWithoutThePropertyRefusesOverrides() {
        assertEquals(IllegalStateException.class, overrideFailure(Map.of()));
    }

    @Test
    void aBootWithThePropertyAllowsThem() {
        assertEquals(IllegalArgumentException.class,
                overrideFailure(Map.of(VidocqBootstrap.INSTANCE_OVERRIDES, "true")));
    }

    @Test
    void thePropertyIgnoresCase() {
        assertEquals(IllegalArgumentException.class,
                overrideFailure(Map.of(VidocqBootstrap.INSTANCE_OVERRIDES, "TRUE")));
    }

    @Test
    void aBootWithThePropertyFalseRefusesOverrides() {
        assertEquals(IllegalStateException.class,
                overrideFailure(Map.of(VidocqBootstrap.INSTANCE_OVERRIDES, "false")));
    }

    /** The class of the exception {@code override(null, ...)} throws in a boot with {@code properties}. */
    private static Class<? extends RuntimeException> overrideFailure(Map<String, String> properties) {
        VidocqBootstrap bootstrap = VidocqBootstrap.create().banner(BannerMode.OFF).extensions(List.of())
                .properties(properties).configure().start();
        try {
            InstanceOverrides overrides = (InstanceOverrides) VaubanContainer.current().getBeanManager();
            Object instance = new Object();
            return assertThrows(RuntimeException.class, () -> overrides.override(null, instance)).getClass();
        } finally {
            bootstrap.shutdown();
        }
    }
}
