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
module acme.faulttolerance {
    requires io.vidocq.runtime.extensions.jakartaee.cassini;
    requires io.vidocq.jakartaee.cassini.api;
    requires io.vidocq.runtime.extensions.microprofile.heisenberg;

    // What the processors generate: Cassini's adapter and routes, Heisenberg's policies, Vauban's components. No
    // package is open.
    provides io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter with acme.faulttolerance.PriorityResource$$CassiniAdapter;
    provides io.vidocq.jakartaee.cassini.spi.gen.RouteProvider with acme.faulttolerance.PriorityResource$$CassiniRoutes;
    provides io.vidocq.microprofile.heisenberg.spi.gen.FaultToleranceCompanion with acme.faulttolerance.FlakyService$$HeisenbergPolicies;
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider with acme.faulttolerance._VaubanComponents;
}
