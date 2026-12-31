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

import java.net.InetAddress;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Server;

/**
 * The reverse proxies a listener trusts to say the scheme, the client address and the host of a request:
 * {@code http.proxy.trusted} and {@code http.proxy.headers} for the {@value ListenerSettings#DEFAULT} and
 * {@value ListenerSettings#HTTPS} listeners, {@code listener.<name>.proxy.*} for another one.
 */
public final class TrustedProxySettings {

    private final ProxySettings settings;

    TrustedProxySettings(ProxySettings settings) {
        this.settings = settings;
    }

    /** Whether {@code address} is one of the trusted proxies. */
    public boolean trusts(InetAddress address) {
        return settings.trusted().contains(address);
    }

    /** Whether a range holds every address: any client can then write what the application reads. */
    public boolean trustsEveryAddress() {
        return settings.trusted().trustsEveryAddress();
    }

    /** The trusted addresses and ranges: {@code 10.0.0.0/8, ::1}. */
    public String ranges() {
        return settings.trusted().describe();
    }

    /** The headers read and from whom: {@code Forwarded from 10.0.0.0/8, ::1}. */
    public String description() {
        return settings.describe();
    }

    /** {@code next}, which sees each request as its client sent it to the first trusted proxy. */
    public Handler apply(Handler next) {
        return settings.apply(next);
    }

    /**
     * Exempts the trusted proxies from the limit of connections per address on {@code builder}: the address of a
     * proxy carries every client it forwards.
     */
    public Server.Builder applyTo(Server.Builder builder) {
        return builder.exemptFromAddressLimit(settings.trusted()::contains);
    }
}
