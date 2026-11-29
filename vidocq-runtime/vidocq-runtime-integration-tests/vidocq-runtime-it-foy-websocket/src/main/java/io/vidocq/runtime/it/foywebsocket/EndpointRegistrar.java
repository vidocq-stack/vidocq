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
package io.vidocq.runtime.it.foywebsocket;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * Adds {@link EchoEndpoint} and {@link ViewEndpoint} to the {@code ServerContainer} Foy puts in the context, with the
 * container's default configurator: the origin policy is Foy's, found by {@code ServiceLoader}.
 */
@WebListener
public class EndpointRegistrar implements ServletContextListener {

    /** A path template with five variables, the most the container supports. */
    public static final String PATH = "/ws/{a}/{b}/{c}/{d}/{e}";
    /** The path of {@link ViewEndpoint}. */
    public static final String VIEW_PATH = "/view";

    @Override
    public void contextInitialized(ServletContextEvent event) {
        ServerContainer container = (ServerContainer) event.getServletContext()
                .getAttribute(ServerContainer.class.getName());
        try {
            container.addEndpoint(ServerEndpointConfig.Builder.create(EchoEndpoint.class, PATH).build());
            container.addEndpoint(ServerEndpointConfig.Builder.create(ViewEndpoint.class, VIEW_PATH).build());
        } catch (DeploymentException e) {
            throw new IllegalStateException("The echo endpoint is refused", e);
        }
    }
}
