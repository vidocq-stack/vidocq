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
 * MicroProfile Config for an application, as the extension {@code config-ravel} of the catalogue.
 *
 * <p>Since 0.6.0 the runtime itself brings Ravel: MicroProfile Config is its one configuration engine
 * (Vidocq/vidocq#925), {@code vidocq-runtime-core} holds the sources and {@code @Inject @ConfigProperty} works in every
 * application. Declaring this extension is no longer needed. It stays so that an application that declares it keeps
 * building: its module still gives the MicroProfile Config API and Ravel's CDI module to the module that requires
 * it.</p>
 */
module io.vidocq.runtime.extensions.microprofile.ravel {
    // Transitive so that a module that requires this one uses @Inject @ConfigProperty without another requires.
    requires transitive io.vidocq.ravel.cdi.vauban;
}
