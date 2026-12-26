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
 * The Jakarta EE layer of Vauban: {@code @Resource} injection on bean instances, kept out of
 * vauban-core so the container stays CDI Lite. EE bricks (huygens, …) depend on this module,
 * which depends on vauban-core.
 */
module io.vidocq.vauban.ee {
    requires transitive jakarta.annotation;
    requires transitive java.naming;
    requires io.vidocq.vauban.api;

    exports io.vidocq.vauban.ee;

    // The @Resource injection of every bean instance, through the vauban-core hook.
    provides io.vidocq.vauban.api.InjectionContributor
            with io.vidocq.vauban.ee.ResourceInjectionContributor;
}
