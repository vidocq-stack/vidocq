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
package io.vidocq.runtime.spi.config;

/**
 * Takes the configurations of a stopped application out of the registry of a MicroProfile Config implementation.
 * The Vidocq extension that brings an implementation provides one, as a service.
 *
 * <p>A registry keeps one configuration per class loader for the life of the JVM, and a container reads its
 * configuration under the class loader of the application and under those it builds on top of it. The standard
 * {@code ConfigProviderResolver.releaseConfig(Config)} takes out one configuration the caller holds: it cannot name
 * those of the other class loaders, which only the implementation knows. Without this service the runtime releases
 * the configuration of the application's class loader alone, in the standard way.</p>
 */
public interface LayerConfigRelease {

    /**
     * Releases the configurations registered under {@code layer} and under every class loader built on it.
     * Called once the application stopped, or when its configuration failed; a second call releases nothing.
     *
     * @param layer the class loader the application booted under, never {@code null}
     */
    void release(ClassLoader layer);
}
