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

import io.vidocq.transport.chappe.api.Request;

import java.net.InetSocketAddress;

/**
 * The dev console's part of the security audit log (ADR 0002): each action request refused for its origin or its
 * credential is one WARNING line on {@value #LOGGER_NAME}, the logger every Vidocq brick shares,
 * {@code event=devconsole.action outcome=denied mechanism=<token|secret|off> user=- remote=… uri=… reason=…}. Unlike
 * {@value ConsoleActions#CROSS_SITE}, which says it once per origin and reason, every refusal is a line: a client
 * that guesses the secret leaves one per guess. Never the token nor the secret, sent or expected.
 */
final class SecurityAudit {

    /** The name of the logger, shared by every Vidocq brick that writes security events. */
    static final String LOGGER_NAME = "io.vidocq.security.audit";
    static final String FOREIGN_ORIGIN = "foreign-origin";
    static final String MISSING_CREDENTIAL = "missing-credential";
    static final String WRONG_CREDENTIAL = "wrong-credential";
    static final String ACTIONS_OFF = "actions-off";

    private static final System.Logger LOG = System.getLogger(LOGGER_NAME);

    private SecurityAudit() {
    }

    /**
     * An action request refused.
     *
     * @param access what the boot asks an action request for: {@code token}, {@code secret} or {@code off}
     * @param reason one of the reason codes of this class
     */
    static void actionRefused(Request request, String access, String reason) {
        if (!LOG.isLoggable(System.Logger.Level.WARNING)) {
            return;
        }
        InetSocketAddress remote = request.remoteAddress();
        String address = remote == null || remote.getAddress() == null ? null : remote.getAddress().getHostAddress();
        LOG.log(System.Logger.Level.WARNING, "event=devconsole.action outcome=denied mechanism=" + access
                + " user=- remote=" + field(address) + " uri=" + field(request.pathInfo()) + " reason=" + reason);
    }

    /** {@code -} for {@code null}; printable ASCII without a space, quote, backslash or {@code =} as is; else quoted. */
    static String field(String raw) {
        if (raw == null) {
            return "-";
        }
        String value = raw.length() > 256 ? raw.substring(0, 256) + "..." : raw;
        StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
        boolean plain = !value.isEmpty();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean printable = c >= ' ' && c < 0x7f;
            plain = plain && printable && " \"\\=".indexOf(c) < 0;
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (printable || (c > 0xa0 && Character.isLetterOrDigit(c))) {
                quoted.append(c);
            } else {
                quoted.append("\\u").append(String.format("%04x", (int) c));
            }
        }
        return plain ? value : quoted.append('"').toString();
    }
}
