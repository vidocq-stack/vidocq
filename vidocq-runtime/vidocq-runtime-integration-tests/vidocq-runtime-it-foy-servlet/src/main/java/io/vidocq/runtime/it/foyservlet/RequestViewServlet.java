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
package io.vidocq.runtime.it.foyservlet;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Answers where the request comes from, as the Servlet API says it: the scheme, whether it is secure, the remote
 * address, the server name and port, and the request URL. With a {@code to} parameter, redirects to that path
 * instead, so that the container writes the absolute {@code Location}.
 */
@WebServlet("/request-view")
public class RequestViewServlet extends HttpServlet {

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String to = req.getParameter("to");
        if (to != null) {
            resp.sendRedirect(to);
            return;
        }
        resp.setContentType("text/plain");
        resp.getWriter().write(String.join("|", req.getScheme(), String.valueOf(req.isSecure()), req.getRemoteAddr(),
                req.getServerName(), String.valueOf(req.getServerPort()), req.getRequestURL()));
    }
}
