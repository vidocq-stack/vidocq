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
 * Huygens' Vauban engine adapter (the documented engine-adapter exception): a
 * {@link jakarta.enterprise.concurrent.spi.ThreadContextProvider} that propagates the
 * CDI request and session contexts on Vauban. The application context is container-wide
 * and always active, so there is nothing to propagate for it.
 *
 * <p>Discovered through {@link java.util.ServiceLoader}: the {@code provides} directive
 * below for the module path, {@code META-INF/services} for the class path. The SPI type
 * comes from {@code jakarta.concurrency}, brought by huygens-core at run time — without
 * it the {@code provides} clause is inert, as nobody uses the service.
 */
module io.vidocq.huygens.cdi.vauban {
    requires static jakarta.concurrency;
    requires static jakarta.cdi;
    requires static jakarta.interceptor;
    requires io.vidocq.vauban.core;
    requires io.vidocq.vauban.webcontexts;

    provides jakarta.enterprise.concurrent.spi.ThreadContextProvider
            with io.vidocq.huygens.cdi.vauban.VaubanThreadContextProvider;
}
