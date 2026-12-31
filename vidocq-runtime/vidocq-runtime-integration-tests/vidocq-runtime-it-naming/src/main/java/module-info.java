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
 * vidocq#297: an application that reaches its {@code "audit"} pool through {@code java:comp/env/jdbc/audit}.
 */
module io.vidocq.runtime.it.naming {
    requires java.naming;
    requires java.sql;
    // @Resource reaches this application through the naming extension, which re-exports vauban-resources
    // (requires transitive jakarta.cdi, itself transitive on jakarta.annotation): no Jakarta API of its own.
    requires io.vidocq.runtime.core;
    requires io.vidocq.runtime.extensions.jakartaee.naming;
    // Reads META-INF/web.xml for the naming extension; a web application gets it from the Servlet extension.
    requires io.vidocq.jakartaee.foy.core;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.pool;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.data;
    requires io.vidocq.runtime.extensions.jakartaee.mansart.transactions;

    // The test boots the runtime without the application layer that `Vidocq.run` creates, so the module
    // declares the providers itself: the beans, and the repositories and entity models Mansart's processor generated.
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.it.naming._VaubanComponents;
    provides io.vidocq.jakartaee.mansart.data.core.GeneratedComponents
            with io.vidocq.runtime.it.naming._MansartComponents;
}
