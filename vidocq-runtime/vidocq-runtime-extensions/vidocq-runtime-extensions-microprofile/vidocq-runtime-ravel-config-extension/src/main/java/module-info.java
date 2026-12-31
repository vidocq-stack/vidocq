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
/**
 * MicroProfile Config for an application, by Ravel: the extension {@code config-ravel} of the catalogue.
 *
 * <p>The runtime reads its configuration through the MicroProfile Config API and brings no implementation
 * (Vidocq/vidocq#925): this extension brings Ravel, its CDI side behind {@code @Inject @ConfigProperty}, and what the
 * runtime needs from an implementation when an application stops. An application declares it, or the extension of
 * another implementation. The sources of the runtime ({@code vidocq.properties}, the properties of the boot, ...) are
 * in {@code vidocq-runtime-core}, as standard {@code ConfigSource}s any implementation discovers.</p>
 */
module io.vidocq.runtime.extensions.microprofile.ravel {
    requires io.vidocq.runtime.spi;
    // Transitive so that a module that requires this one uses @Inject @ConfigProperty without another requires.
    requires transitive io.vidocq.microprofile.ravel.cdi.vauban;

    // Not exported: the runtime finds the release as a service.
    provides io.vidocq.runtime.spi.config.LayerConfigRelease
            with io.vidocq.runtime.extensions.microprofile.ravel.RavelLayerConfigRelease;
}
