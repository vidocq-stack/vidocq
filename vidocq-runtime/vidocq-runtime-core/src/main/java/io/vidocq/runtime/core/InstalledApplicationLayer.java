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

import io.vidocq.runtime.spi.ApplicationLayer;

import java.util.Optional;

/**
 * The {@link ApplicationLayer} of this JVM: the layer {@link VidocqAppLayer} installed, read at each call,
 * so that a dev reload's new layer is the one an extension sees. Found by {@link java.util.ServiceLoader}:
 * an extension calls {@link ApplicationLayer#current()}, never this class.
 */
public final class InstalledApplicationLayer implements ApplicationLayer {

    /** Called by {@link java.util.ServiceLoader}. */
    public InstalledApplicationLayer() {
        // Nothing to set up: the service loader only needs this public no-argument constructor.
    }

    @Override
    public Optional<ModuleLayer> layer() {
        return Optional.ofNullable(VidocqAppLayer.installedLayer());
    }

    /**
     * {@link Vidocq#applicationModule()}, else the module of the test layer of a {@code @VidocqTest}: nothing calls
     * {@code Vidocq.run} there and no property names the module, yet the test layer is made of it alone
     * (BUG-20261223-02).
     */
    @Override
    public Optional<Module> module() {
        Module named = Vidocq.applicationModule();
        return Optional.ofNullable(named != null ? named : VidocqAppLayer.testModule());
    }
}
