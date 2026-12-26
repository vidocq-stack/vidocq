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
 * Huygens — Jakarta Concurrency 3.1 implementation (incubator scaffold H0, see PLAN.md).
 *
 * <p>The engine stays unexported until the milestones that fill it (H1 and following);
 * the spec API is re-exported so that an application depends on this brick alone.
 * Context propagation goes through the spec's own SPI,
 * {@code jakarta.enterprise.concurrent.spi.ThreadContextProvider}, implemented by
 * container adapters such as {@code huygens-cdi-vauban} — never by a dependency on a
 * container implementation.
 */
module io.vidocq.huygens.core {
    requires transitive jakarta.concurrency;
    uses jakarta.enterprise.concurrent.spi.ThreadContextProvider;

    // The assembly API (Huygens): what a container adapter or a Vidocq runtime
    // extension uses to create the default managed resources. The engine itself
    // stays unexported.
    exports io.vidocq.huygens.core;
}
