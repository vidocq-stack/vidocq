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
module io.vidocq.runtime.extensions.essentials.chappe {
    requires transitive io.vidocq.runtime.spi;
    requires io.vidocq.jakartaee.vauban.core;
    requires transitive io.vidocq.transport.chappe.api;
    // ChappeMountPoint.webSocket names WebSocketHandler; the type=websocket and type=static mounts
    requires transitive io.vidocq.transport.chappe.websocket;
    requires io.vidocq.transport.chappe.files;
    requires static java.net.http;
    // for the tests only, which read the log records; nothing in the module logs through java.util.logging
    requires static java.logging;

    exports io.vidocq.runtime.extensions.essentials.chappe;
    exports io.vidocq.runtime.extensions.essentials.chappe.spi;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.essentials.chappe.ChappeEngineExtension,
                 io.vidocq.runtime.extensions.essentials.chappe.ChappeMountConfigExtension,
                 io.vidocq.runtime.extensions.essentials.chappe.ChappeServerBootstrap;

    uses io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;

    provides io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider
            with io.vidocq.runtime.extensions.essentials.chappe.StaticMountHandlerProvider;
}
