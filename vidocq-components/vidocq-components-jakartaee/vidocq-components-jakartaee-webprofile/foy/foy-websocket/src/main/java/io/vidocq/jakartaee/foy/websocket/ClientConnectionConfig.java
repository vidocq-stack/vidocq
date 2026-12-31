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

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Decoder;
import jakarta.websocket.Encoder;
import jakarta.websocket.Extension;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLContext;

/**
 * The configuration of one connection of a client: the one the application gave for everything but the user
 * properties, which are this connection's own copy, as on the server ({@link ConnectionConfig}).
 */
final class ClientConnectionConfig implements ClientEndpointConfig, SessionConfig {

    private final ClientEndpointConfig registered;
    private final Class<?> endpointClass;
    private final ConnectionProperties userProperties;

    ClientConnectionConfig(ClientEndpointConfig registered, Class<?> endpointClass) {
        this.registered = registered;
        this.endpointClass = endpointClass;
        this.userProperties = new ConnectionProperties(registered.getUserProperties());
    }

    @Override
    public ClientEndpointConfig registered() {
        return registered;
    }

    /** The endpoint class: a client has no path that would tell two endpoints of one class apart. */
    @Override
    public Object scope() {
        return endpointClass;
    }

    /** This connection's user properties: mutable, safe to use from any thread. */
    @Override
    public Map<String, Object> getUserProperties() {
        return userProperties.map();
    }

    @Override
    public void opened(InetSocketAddress remote, InetSocketAddress local) {
        userProperties.opened(remote, local);
    }

    @Override
    public List<String> getPreferredSubprotocols() {
        return registered.getPreferredSubprotocols();
    }

    @Override
    public List<Extension> getExtensions() {
        return registered.getExtensions();
    }

    @Override
    public SSLContext getSSLContext() {
        return registered.getSSLContext();
    }

    @Override
    public Configurator getConfigurator() {
        return registered.getConfigurator();
    }

    @Override
    public List<Class<? extends Encoder>> getEncoders() {
        return registered.getEncoders();
    }

    @Override
    public List<Class<? extends Decoder>> getDecoders() {
        return registered.getDecoders();
    }
}
