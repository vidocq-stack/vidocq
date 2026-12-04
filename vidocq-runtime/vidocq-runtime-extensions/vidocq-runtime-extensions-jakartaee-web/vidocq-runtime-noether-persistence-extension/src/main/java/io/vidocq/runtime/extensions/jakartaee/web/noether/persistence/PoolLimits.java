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
package io.vidocq.runtime.extensions.jakartaee.web.noether.persistence;

import io.vidocq.noether.jpa.core.spi.ConnectionLimit;
import io.vidocq.runtime.spi.VidocqConfiguration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@code maxSize} of the application's Mansart pools, as its configuration sets it: the {@code vidocq.pool.*} keys
 * are those of the pool extension, which this module does not depend on.
 */
final class PoolLimits {

    private static final String PREFIX = "vidocq.pool.";
    private static final AtomicReference<VidocqConfiguration> CONFIGURATION = new AtomicReference<>();

    private PoolLimits() {
    }

    static void start(VidocqConfiguration configuration) {
        CONFIGURATION.set(configuration);
    }

    static void stop() {
        CONFIGURATION.set(null);
    }

    /**
     * The limit of the pool {@code name}, {@code null} for the default one. Empty when the configuration opens no such
     * pool, its {@code DataSource} then comes from the application, or leaves it at its default size.
     */
    static Optional<ConnectionLimit> of(String name) {
        VidocqConfiguration configuration = CONFIGURATION.get();
        String pool = name == null ? PREFIX : PREFIX + name + ".";
        if (configuration == null || configuration.property(pool + "url").filter(url -> !url.isBlank()).isEmpty()) {
            return Optional.empty();
        }
        String setting = pool + "maxSize";
        return configuration.property(setting).map(size -> new ConnectionLimit(Integer.parseInt(size), setting));
    }
}
