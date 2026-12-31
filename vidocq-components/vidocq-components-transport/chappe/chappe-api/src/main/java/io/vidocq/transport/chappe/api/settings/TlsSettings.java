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

import java.util.Optional;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Server;

/**
 * What a listener speaks over TLS: the server's key material and the trust material that checks a client
 * certificate, read from {@code tls.*} for the {@value ListenerSettings#HTTPS} listener and from
 * {@code listener.<name>.tls.*} for another one; and the {@code Strict-Transport-Security} header of
 * {@code https.hsts.*} or {@code listener.<name>.hsts.*}.
 */
public final class TlsSettings {

    private final TlsConfiguration.Https https;

    TlsSettings(TlsConfiguration.Https https) {
        this.https = https;
    }

    /** The context of the listener: its engines speak the protocols and the cipher suites of the settings. */
    public SSLContext sslContext() {
        return https.sslContext();
    }

    /** Whether a client is asked for a certificate. */
    public ClientAuth clientAuth() {
        return https.clientAuth();
    }

    /** The protocols, the cipher suites, the key entry served and the client certificate asked, in a few words. */
    public String description() {
        return TlsMaterial.describe(https.sslContext());
    }

    /** The value of the {@code Strict-Transport-Security} header the listener adds; empty when it adds none. */
    public Optional<String> hstsHeader() {
        return Optional.ofNullable(https.hsts()).map(Hsts::header);
    }

    /**
     * {@code next}, whose responses carry the {@code Strict-Transport-Security} header of the settings unless they
     * have one already; {@code next} itself when the settings ask for none.
     */
    public Handler withHsts(Handler next) {
        return https.hsts() == null ? next : https.hsts().apply(next);
    }

    /** Sets the context and the client certificate mode on {@code builder}. */
    public Server.Builder applyTo(Server.Builder builder) {
        return builder.tls(https.sslContext(), https.clientAuth());
    }
}
