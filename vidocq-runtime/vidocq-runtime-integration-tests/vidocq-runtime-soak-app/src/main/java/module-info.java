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
/** The application under the soak test (#272): REST and Data from the petstore, a servlet and JSP pages. */
module io.vidocq.runtime.soak.app {
    requires java.sql;
    requires java.management;
    // What the heap held after the last collection.
    requires jdk.management;

    requires io.vidocq.runtime.extensions.jakartaee.cassini;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.pool;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.data;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.transactions;
    requires io.vidocq.runtime.extensions.jakartaee.foy;
    // JSP pages: vidocq:generate compiles them into this module, which reads what they use.
    requires io.vidocq.runtime.extensions.jakartaee.ibarra;
    requires io.vidocq.runtime.extensions.microprofile.ravel;
    // The counters of the pool, for /soak/metrics.
    requires io.vidocq.jakartaee.mansart.pool.core;
}
