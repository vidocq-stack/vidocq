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
package io.vidocq.transport.chappe.api.settings;

import java.security.KeyManagementException;
import java.security.SecureRandom;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * The context of a TLS listener: an initialised context of the JDK whose engines speak the protocols and offer the
 * cipher suites of the configuration, no other.
 *
 * <p>Chappe takes an {@link SSLContext} and creates one engine per connection from it; the protocols and the cipher
 * suites belong to the engine, so they are set here, as each engine is created. Chappe then changes the ALPN
 * protocols and the client authentication of the engine's parameters, and leaves the rest as it found it.
 *
 * <p>It gives engines only: a socket of the JDK's own factories would ignore the restriction, so asking for a socket
 * factory fails.
 */
final class ListenerSslContext extends SSLContext {

    private final String description;

    /**
     * @param initialised  the context of the JDK, already initialised with its key and trust material
     * @param protocols    the protocols an engine speaks
     * @param cipherSuites the cipher suites an engine offers, in order, none for the JDK's
     * @param description  what the context speaks, for the startup report
     */
    ListenerSslContext(SSLContext initialised, String[] protocols, String[] cipherSuites, String description) {
        super(
                new Restricted(initialised, protocols.clone(), cipherSuites.clone()),
                initialised.getProvider(),
                initialised.getProtocol());
        this.description = description;
    }

    /** What the context speaks, for the startup report. */
    String description() {
        return description;
    }

    private static final class Restricted extends SSLContextSpi {

        private final SSLContext delegate;
        private final String[] protocols;
        private final String[] cipherSuites;

        Restricted(SSLContext delegate, String[] protocols, String[] cipherSuites) {
            this.delegate = delegate;
            this.protocols = protocols;
            this.cipherSuites = cipherSuites;
        }

        @Override
        protected void engineInit(KeyManager[] keys, TrustManager[] trust, SecureRandom random)
                throws KeyManagementException {
            throw new KeyManagementException("the context of a listener is initialised from its configuration");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            throw new UnsupportedOperationException("the context of a listener gives engines only");
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            throw new UnsupportedOperationException("the context of a listener gives engines only");
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return restricted(delegate.createSSLEngine());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return restricted(delegate.createSSLEngine(host, port));
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetDefaultSSLParameters() {
            return restricted(delegate.getDefaultSSLParameters());
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }

        private SSLEngine restricted(SSLEngine engine) {
            engine.setUseClientMode(false);
            engine.setSSLParameters(restricted(engine.getSSLParameters()));
            return engine;
        }

        private SSLParameters restricted(SSLParameters parameters) {
            parameters.setProtocols(protocols);
            if (cipherSuites.length > 0) {
                parameters.setCipherSuites(cipherSuites);
                // The order of the configuration is the server's preference.
                parameters.setUseCipherSuitesOrder(true);
            }
            return parameters;
        }
    }
}
