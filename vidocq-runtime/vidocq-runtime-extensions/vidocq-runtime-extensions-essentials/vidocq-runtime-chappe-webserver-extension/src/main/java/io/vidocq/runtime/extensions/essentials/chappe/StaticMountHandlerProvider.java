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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.settings.MountSettings;
import io.vidocq.transport.chappe.files.StaticFileHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.ChainableHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountOrder;


/**
 * Provider builtin serving static content via {@link StaticFileHandler}.
 *
 * <h3>Supported properties</h3>
 * <pre>{@code
 * vidocq.http.mount.<name>.type = static
 * vidocq.http.mount.<name>.path = / # HTTP prefix (declared on the reader side)
 * vidocq.http.mount.<name>.classpath = static # base classpath (mutually exclusive with filesystem)
 * vidocq.http.mount.<name>.filesystem = /var/www/ui # base filesystem (mutually exclusive with classpath)
 * vidocq.http.mount.<name>.index = index.html # index name (default: index.html)
 * vidocq.http.mount.<name>.clean-urls = true # extensionless URLs -> .html sibling (default: false)
 * vidocq.http.mount.<name>.cache-control = max-age=3600 # header Cache-Control (optional)
 * vidocq.http.mount.<name>.cache-in-memory= true # default: false
 * }</pre>
 */
public final class StaticMountHandlerProvider implements MountHandlerProvider {

    @Override
    public String type() {
        return "static";
    }

    /** Chappe builds the handler from the keys of the mount: {@code StaticFileHandler.of(MountSettings)}. */
    @Override
    public Handler create(MountConfig cfg) {
        // through the configuration of the mount, which remembers the keys it was asked for
        return passingOnWhatItLacks(
                StaticFileHandler.of(MountSettings.of(VidocqChappeSettings.of(cfg.vidocqConfig()), cfg.name())));
    }

    @Override
    public int order() {
        return MountOrder.STATIC;
    }

    /**
     * Static files share a prefix (vidocq#802): a request for a file the mount does not have, or with a
     * method other than GET and HEAD, goes to the next mount of the prefix. Alone on its prefix, the mount
     * answers it, a 404 or a 405.
     */
    static ChainableHandler passingOnWhatItLacks(Handler files) {
        return new ChainableHandler() {
            @Override
            public Response handle(Request request) throws Exception {
                return files.handle(request);
            }

            @Override
            public Response handleIfServed(Request request) throws Exception {
                HttpMethod method = request.method();
                if (method != HttpMethod.GET && method != HttpMethod.HEAD) return null;
                Response response = files.handle(request);
                return response.status().code() == NOT_FOUND ? null : response;
            }
        };
    }

    private static final int NOT_FOUND = 404;
}
