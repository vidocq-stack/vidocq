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
package io.vidocq.runtime.extensions.essentials.devconsole;

import java.net.InetAddress;
import java.util.Locale;

/**
 * Keeps other sites out of the console through DNS rebinding: a page of {@code evil.example.com} whose name is made
 * to resolve to {@code 127.0.0.1} reaches the console's port as a same-origin request, but its {@code Host} header
 * still says {@code evil.example.com}. The console answers only a request whose {@code Host} is one of its own
 * addresses, optionally followed by the port it bound:
 * <ul>
 *   <li>{@code localhost}, {@code 127.0.0.1} or {@code [::1]};</li>
 *   <li>the configured host, whatever it is;</li>
 *   <li>when the configured host is not a loopback one, the console being open to the network, any IP address: a
 *       browser writes the address it was given, and an address, unlike a name, cannot be rebound.</li>
 * </ul>
 * Anything else, a missing {@code Host} included, gets {@code 403}.
 */
final class HostGuard {

    private final String configuredHost;
    private final boolean openToTheNetwork;

    /** @param configuredHost the host the console listens on, as configured: a name or an address, no brackets */
    HostGuard(String configuredHost) {
        this.configuredHost = configuredHost.toLowerCase(Locale.ROOT);
        this.openToTheNetwork = !loopback(this.configuredHost);
    }

    /**
     * Whether the configured host is not {@code localhost} nor a loopback address: the console is then open to the
     * network, and this guard lets in any IP address, which any client that is no browser can write. A {@code Host}
     * then proves nothing about who sent the request, so the actions need a credential the snapshot does not hand
     * out ({@link ConsoleActions.Access}).
     */
    boolean openToTheNetwork() {
        return openToTheNetwork;
    }

    /**
     * Whether a request carrying {@code host} may be answered.
     *
     * @param host      the {@code Host} header, such as {@code localhost:8888}, or {@code null}
     * @param boundPort the port the console listens on, {@code 0} while it is not known yet
     */
    boolean allows(String host, int boundPort) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        if (host.startsWith("[")) {
            return allowsBracketed(host, boundPort);
        }
        int colon = host.lastIndexOf(':');
        String name = colon < 0 ? host : host.substring(0, colon);
        String port = colon < 0 ? null : host.substring(colon + 1);
        if (name.indexOf(':') >= 0) {
            return false; // an IPv6 address without its brackets
        }
        return allowsNameAndPort(name, port, boundPort);
    }

    /** {@link #allows} for a {@code host} that starts with a bracket: an IPv6 address, maybe followed by a port. */
    private boolean allowsBracketed(String host, int boundPort) {
        int close = host.indexOf(']');
        if (close < 0) {
            return false;
        }
        String name = host.substring(1, close);
        String rest = host.substring(close + 1);
        if (!rest.isEmpty() && !rest.startsWith(":")) {
            return false;
        }
        return ipAddress(name) && allowsNameAndPort(name, rest.isEmpty() ? null : rest.substring(1), boundPort);
    }

    /** Whether {@code port}, when there is one, is the bound port, and {@code name} one the console answers to. */
    private boolean allowsNameAndPort(String name, String port, int boundPort) {
        return (port == null || samePort(port, boundPort)) && allowedName(name.toLowerCase(Locale.ROOT));
    }

    private boolean allowedName(String name) {
        return name.equals("localhost") || name.equals("127.0.0.1") || name.equals("::1")
                || name.equals(configuredHost) || (openToTheNetwork && ipAddress(name));
    }

    /** Whether {@code port} is the bound port, written as ASCII digits. */
    private static boolean samePort(String port, int boundPort) {
        if (boundPort <= 0 || port.isEmpty() || port.length() > 5
                || !port.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return false;
        }
        return Integer.parseInt(port) == boundPort;
    }

    /** Whether {@code name} is an IPv4 or IPv6 address literal, read from the text alone: no name is resolved. */
    private static boolean ipAddress(String name) {
        if (name.isEmpty() || !name.chars().allMatch(c -> Character.digit(c, 16) >= 0 || c == '.' || c == ':'
                || c == '%')) {
            return false;
        }
        try {
            InetAddress.ofLiteral(name);
            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    /** Whether {@code host} names this machine only: {@code localhost}, or a loopback address literal. */
    private static boolean loopback(String host) {
        if (host.equals("localhost")) {
            return true;
        }
        return ipAddress(host) && InetAddress.ofLiteral(host).isLoopbackAddress();
    }
}
