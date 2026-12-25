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
 * Project editing shared by the Vidocq CLI and the Vidocq Maven plugin (Vidocq/vidocq#314): the extension
 * catalog, the pom and {@code module-info.java} editors, and the extension add/remove flow that drives them.
 * It reads and writes text only, so the CLI runs it on the module path and the plugin on its class path.
 */
module io.vidocq.runtime.tooling {
    requires java.xml;
    // The doctor's API names KeyCatalog: who requires the tooling reads the key descriptions too.
    requires transitive io.vidocq.runtime.config.keys;

    exports io.vidocq.runtime.tooling;

    // The writer of api-inventory.txt (Vidocq/vidocq#288), which vidocq-build-info-maven-plugin finds by name on its
    // class path, through META-INF/services: the same provider, declared twice.
    provides java.util.spi.ToolProvider with io.vidocq.runtime.tooling.ApiInventoryTool;
}
