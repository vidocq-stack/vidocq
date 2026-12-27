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
 * The application of the extensions-at-start IT: every brick that has a build compatible extension, in one packaged
 * application, with one use of each so that its extension has something to do at build.
 */
module io.vidocq.runtime.it.extensionsatstart {
    requires io.vidocq.runtime.extensions.jakartaee.core.cassini;
    requires io.vidocq.runtime.extensions.microprofile.ravel;
    requires io.vidocq.runtime.extensions.microprofile.cervantes;
    requires io.vidocq.runtime.extensions.microprofile.cyrano;
    requires io.vidocq.runtime.extensions.microprofile.heisenberg;
    requires io.vidocq.runtime.extensions.microprofile.dirac;
    requires io.vidocq.runtime.extensions.microprofile.grimm.openapi;
    requires io.vidocq.runtime.extensions.microprofile.humboldt;
    requires io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;
    requires io.vidocq.runtime.extensions.jakartaee.web.mansart.data;
    requires io.vidocq.runtime.extensions.jakartaee.web.mansart.transactions;
    requires io.vidocq.runtime.extensions.jakartaee.web.noether.persistence;
    requires io.vidocq.runtime.extensions.jakartaee.web.foy;
    requires io.vidocq.runtime.extensions.jakartaee.web.kerckhoffs;
    requires io.vidocq.runtime.extensions.jakartaee.web.naming;
    // @Resource reaches this application through the naming extension, which re-exports vauban-resources
    // (requires transitive jakarta.cdi, itself transitive on jakarta.annotation): no Jakarta API of its own.
    requires java.sql;
}
