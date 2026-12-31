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
module io.vidocq.runtime.spi {
    // The CDI API an extension is written with (BeanManager): never the container Vidocq starts, which stays an
    // implementation detail (Vidocq/vidocq#1175).
    requires transitive jakarta.cdi;
    // Vauban's public API, never its implementation: what Vauban generates for the beans of a module that reads this
    // SPI, _VaubanComponents, implements its VaubanComponentProvider. The module then needs no line of its own for it.
    requires transitive io.vidocq.jakartaee.vauban.api;

    exports io.vidocq.runtime.spi;
    exports io.vidocq.runtime.spi.config;
    // Checkpoint and Restore, the CDI events an application observes around a process snapshot (vidocq#496).
    exports io.vidocq.runtime.spi.event;
    // Startup report: contributors, and the launch mode the extensions read too.
    exports io.vidocq.runtime.spi.report;

    uses io.vidocq.runtime.spi.VidocqExtension;
    // ApplicationLayer.current(): the runtime says where it booted the application (vidocq#96).
    uses io.vidocq.runtime.spi.ApplicationLayer;
}
