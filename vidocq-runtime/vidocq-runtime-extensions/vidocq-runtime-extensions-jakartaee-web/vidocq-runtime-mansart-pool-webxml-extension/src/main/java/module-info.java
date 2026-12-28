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
 * Glue between the Mansart Pool and Servlet (Foy) extensions: the {@code <data-source>}s of {@code web.xml} and of the
 * web fragments, which Foy reads, are pools of Mansart. Nothing to require from the application: the runtime resolves
 * every module of its module path, and the pool extension finds the declarations through {@code ServiceLoader}. Neither
 * extension knows this module, and each works without the other.
 */
module io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml {
    requires io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;
    requires io.vidocq.foy.core;
    requires java.xml; // the line of a descriptor that cannot be read

    provides io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.PoolDeclarations
            with io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml.WebXmlPools;
}
