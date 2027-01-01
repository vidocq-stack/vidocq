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
package io.vidocq.microprofile.cervantes.jaxrs;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;

import java.util.Locale;

/**
 * The security audit log of Cervantes (ADR 0002 of the runtime): one line per bearer token the authentication filter
 * accepts (INFO) or refuses (WARNING), on the {@link System.Logger} {@value #LOGGER_NAME}, which every Vidocq brick
 * shares. A line is {@code event=token outcome=… mechanism=MP-JWT user=… remote=- uri=… reason=…}: the token's
 * name ({@code upn}, {@code preferred_username} or {@code sub}) once it is accepted, a reason code when it is
 * refused, never the token nor a claim of a refused one. A JAX-RS filter sees no remote address: the field is
 * {@code -}. A value is quoted and escaped when it holds anything but plain printable ASCII.
 */
final class SecurityAudit {

    /** The name of the logger, shared by every Vidocq brick that writes security events. */
    static final String LOGGER_NAME = "io.vidocq.security.audit";
    /** The longest value of a field, in characters. */
    static final int MAX_VALUE_LENGTH = 256;
    private static final String MECHANISM = "MP-JWT";

    private static final System.Logger LOG = System.getLogger(LOGGER_NAME);

    private static final String CLAIMS = "claims";
    private static final String EXPIRED = "expired";
    private static final String NOT_YET_VALID = "not-yet-valid";
    private static final String ENCRYPTION = "encryption";
    private static final String ALGORITHM = "algorithm";
    private static final String KEY = "key";
    private static final String MALFORMED = "malformed";

    /** The first fragment a message holds names its code; the order settles the messages that hold several. */
    private static final String[][] RULES = {
            {"claim is older than", CLAIMS}, {"older than", EXPIRED}, {EXPIRED, EXPIRED},
            {"not yet valid", NOT_YET_VALID}, {"in the future", NOT_YET_VALID},
            {"issuer", "issuer"}, {"audience", "audience"},
            {"jwe", ENCRYPTION}, {"encrypt", ENCRYPTION}, {"decrypt", ENCRYPTION},
            {"unsigned", ALGORITHM}, {"alg", ALGORITHM}, {"crit", MALFORMED},
            {"signature", "signature"}, {KEY, KEY}, {"jwks", KEY},
            {"claim", CLAIMS},
            {"base64", MALFORMED}, {"json", MALFORMED}, {"parts", MALFORMED}, {"empty token", MALFORMED},
    };

    private SecurityAudit() {}

    /** The filter accepted a token whose caller is {@code user}. */
    static void tokenAccepted(ContainerRequestContext request, String user) {
        write(System.Logger.Level.INFO, "success", request, user, null);
    }

    /** The filter refused a token for the reason the validator gave, written as a {@linkplain #reasonCode code}. */
    static void tokenRefused(ContainerRequestContext request, String validatorMessage) {
        write(System.Logger.Level.WARNING, "failure", request, null, reasonCode(validatorMessage));
    }

    private static void write(System.Logger.Level level, String outcome, ContainerRequestContext request,
                              String user, String reason) {
        if (!LOG.isLoggable(level)) return;
        LOG.log(level, "event=token outcome=" + outcome + " mechanism=" + MECHANISM + " user=" + value(user)
                + " remote=- uri=" + value(path(request)) + " reason=" + value(reason));
    }

    /**
     * The raw path of the request, or {@code null} when the runtime gives none: a line of the log never decides the
     * outcome of a request, so a context that cannot answer (a test double, a partial implementation, a target the runtime
     * accepted but that is no URI) writes {@code -}.
     */
    private static String path(ContainerRequestContext request) {
        try {
            UriInfo uri = request.getUriInfo();
            return uri == null || uri.getRequestUri() == null ? null : uri.getRequestUri().getRawPath();
        } catch (RuntimeException _) {
            // A target that is no URI (IllegalArgumentException), or a context that cannot answer.
            return null;
        }
    }

    /**
     * The reason code of a validator's message: {@code malformed}, {@code algorithm}, {@code signature},
     * {@code encryption}, {@code key}, {@code expired}, {@code not-yet-valid}, {@code issuer}, {@code audience},
     * {@code claims}, or {@code invalid} for any other. Only the text before the first {@code (} or {@code :} is read:
     * what follows may quote the token (a {@code kid}, an {@code alg}).
     */
    static String reasonCode(String validatorMessage) {
        String m = validatorMessage == null ? "" : validatorMessage.toLowerCase(Locale.ROOT);
        int end = m.length();
        for (char stop : new char[] {'(', ':'}) {
            int at = m.indexOf(stop);
            if (at >= 0 && at < end) end = at;
        }
        String text = m.substring(0, end);
        String code = "invalid";
        for (String[] rule : RULES) {
            if (text.contains(rule[0])) {
                code = rule[1];
                break;
            }
        }
        return code;
    }

    /** {@code -} for {@code null}; as is when plain printable ASCII; quoted, with every unsafe character escaped. */
    static String value(String raw) {
        if (raw == null) return "-";
        String cut = raw.length() > MAX_VALUE_LENGTH ? raw.substring(0, MAX_VALUE_LENGTH) + "..." : raw;
        boolean plain = !cut.isEmpty()
                && cut.chars().allMatch(c -> c > ' ' && c < 0x7f && "\"\\=".indexOf(c) < 0);
        if (plain) return cut;
        var quoted = new StringBuilder("\"");
        for (int i = 0; i < cut.length(); i++) {
            char c = cut.charAt(i);
            int type = Character.getType(c);
            boolean unsafe = Character.isISOControl(c) || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            if (unsafe) quoted.append("\\u").append(String.format("%04x", (int) c));
            else if (c == '"' || c == '\\') quoted.append('\\').append(c);
            else quoted.append(c);
        }
        return quoted.append('"').toString();
    }
}
