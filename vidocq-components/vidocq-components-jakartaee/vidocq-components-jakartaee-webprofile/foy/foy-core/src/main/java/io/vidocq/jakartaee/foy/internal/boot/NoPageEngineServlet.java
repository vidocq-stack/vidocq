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
package io.vidocq.jakartaee.foy.internal.boot;

import jakarta.servlet.GenericServlet;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * The container's stand-in, in a deployment without a page engine, on {@code *.jsp}, {@code *.jspx} and the
 * {@code jsp-property-group} patterns no application servlet maps: it answers 500 so that the default servlet never
 * sends a page as its source (BUG-20261210-115), as Jetty's {@code NoJspServlet} does. It writes the status itself
 * rather than throw, so that a request for a page logs nothing. Like the container default servlet, it is no
 * registration and is never initialised: it reads no configuration.
 */
final class NoPageEngineServlet extends GenericServlet {

    /** The message of the 500 it answers. */
    static final String MESSAGE = "JSP support is not configured: no page engine is deployed";

    @Override
    public void service(ServletRequest req, ServletResponse res) throws IOException {
        if (res instanceof HttpServletResponse http) {
            http.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MESSAGE);
        }
    }
}
