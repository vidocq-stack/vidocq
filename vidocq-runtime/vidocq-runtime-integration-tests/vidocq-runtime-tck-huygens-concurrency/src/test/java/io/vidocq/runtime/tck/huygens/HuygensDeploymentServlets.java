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
package io.vidocq.runtime.tck.huygens;

import io.vidocq.runtime.arquillian.DeploymentServlets;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRegistration;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.arquillian.container.spi.client.protocol.metadata.Servlet;

/**
 * Publishes each servlet of the deployment in the protocol metadata, named by its simple
 * class name — the name Arquillian's URL resource provider looks up for
 * {@code @ArquillianResource(SomeServlet.class) URL} injections. Found by the embedded
 * container's service loader.
 */
public final class HuygensDeploymentServlets implements DeploymentServlets {

    /** Created by the container's service loader. */
    public HuygensDeploymentServlets() {
        // Stateless.
    }

    @Override
    public void contribute(HTTPContext httpContext, String contextPath) {
        ServletContext context = CapturedServletContext.last();
        if (context == null) {
            return;
        }
        // The base URI is the application context: the TCK appends the servlet path
        // (the simple class name) itself when it builds the request URL.
        String base = "/".equals(contextPath) ? "" : contextPath;
        for (ServletRegistration registration : context.getServletRegistrations().values()) {
            String className = registration.getClassName();
            if (className == null) {
                continue;
            }
            String simpleName = className.substring(className.lastIndexOf('.') + 1);
            httpContext.add(new Servlet(simpleName, base));
        }
    }
}
