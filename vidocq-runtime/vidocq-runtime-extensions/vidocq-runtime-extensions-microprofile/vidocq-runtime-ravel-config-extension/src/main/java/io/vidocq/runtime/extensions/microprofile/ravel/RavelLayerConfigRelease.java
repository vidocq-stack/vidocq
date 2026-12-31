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
package io.vidocq.runtime.extensions.microprofile.ravel;

import io.vidocq.microprofile.ravel.spi.LayeredConfigProviderResolver;
import io.vidocq.runtime.spi.config.LayerConfigRelease;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;

/**
 * Releases the configurations Ravel holds for a stopped application: the one of its class loader and those of the
 * class loaders the container built on it, which only Ravel's registry can name.
 */
public final class RavelLayerConfigRelease implements LayerConfigRelease {

    @Override
    public void release(ClassLoader layer) {
        ConfigProviderResolver resolver = ConfigProviderResolver.instance();
        if (resolver instanceof LayeredConfigProviderResolver ravel) {
            ravel.releaseConfigs(layer);
        } else {
            // Another implementation answers although this extension is on the path: release what the API can name.
            resolver.releaseConfig(resolver.getConfig(layer));
        }
    }
}
