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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.HandlesTypes;
import jakarta.websocket.Endpoint;
import jakarta.websocket.server.ServerApplicationConfig;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpoint;

import java.util.EnumSet;
import java.util.Set;

/**
 * Publishes the web application's WebSocket container when it starts (WEBSOCKET.md section 5.3
 * step 1): the {@code jakarta.websocket.server.ServerContainer} attribute, which Atmosphere looks
 * for, and the handshake filter on {@code /*}, after the application's own filters; and the listener that closes
 * the WebSocket sessions authenticated under an HTTP session when it ends ({@link HttpSessionWatch}).
 * It deploys the endpoints the scan found ({@link ScannedEndpoints}).
 */
@HandlesTypes({ServerEndpoint.class, Endpoint.class, ServerApplicationConfig.class})
public final class WebSocketInitializer implements ServletContainerInitializer {

    /** The name of the handshake filter. */
    private static final String FILTER_NAME = "io.vidocq.jakartaee.foy.websocket";

    /**
     * Creates the container and registers the filter.
     *
     * @throws IllegalArgumentException when the init parameter
     *         {@code io.vidocq.foy.websocket.allowed-origins}, {@code io.vidocq.foy.websocket.require-same-scheme}
     *         or one of {@link SessionLimits} is malformed: it escapes on purpose, so the deployment stops
     * @throws ServletException when an endpoint the scan found is refused: the deployment stops too
     */
    @Override
    public void onStartup(Set<Class<?>> classes, ServletContext context) throws ServletException {
        OriginPolicy origins = OriginPolicy.parse(context.getInitParameter(OriginPolicy.INIT_PARAMETER),
                context.getInitParameter(OriginPolicy.SETTING_NAME_PARAMETER));
        if (OriginPolicy.sameSchemeRequired(context.getInitParameter(OriginPolicy.SAME_SCHEME_PARAMETER))) {
            origins = origins.requireSameScheme(
                    context.getInitParameter(OriginPolicy.SAME_SCHEME_SETTING_NAME_PARAMETER));
        }
        var instantiator = context.getAttribute(ComponentInstantiator.ATTRIBUTE) instanceof ComponentInstantiator i
                ? i : null;
        var container = new FoyServerContainer(origins, instantiator, SessionLimits.of(context::getInitParameter),
                context.getAttribute(WebSocketConnector.ATTRIBUTE) instanceof WebSocketConnector c ? c : null);
        context.setAttribute(ServerContainer.class.getName(), container);
        context.addListener(new HttpSessionWatch(container));
        context.addListener(new DeploymentWatch(container));
        FoyContainerProvider.deployed(context.getClassLoader(), container);
        FilterRegistration.Dynamic filter = context.addFilter(FILTER_NAME, new HandshakeFilter(container));
        filter.setAsyncSupported(true);
        filter.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/*");
        if (classes != null) {
            new ScannedEndpoints(classes, container).deploy();
        }
    }
}
