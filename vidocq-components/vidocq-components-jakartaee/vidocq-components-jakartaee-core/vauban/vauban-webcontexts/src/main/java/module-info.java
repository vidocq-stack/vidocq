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
 * The CDI session context, independent of the transport that carries the session.
 */
module io.vidocq.jakartaee.vauban.webcontexts {
    requires transitive jakarta.cdi;
    // Passivation.importingBeanManager(): session values written by one container are read into another
    // (Vidocq dev swap, foy#114).
    requires io.vidocq.jakartaee.vauban.api;

    exports io.vidocq.jakartaee.vauban.webcontexts;

    provides jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension
            with io.vidocq.jakartaee.vauban.webcontexts.WebContextsExtension;
}
