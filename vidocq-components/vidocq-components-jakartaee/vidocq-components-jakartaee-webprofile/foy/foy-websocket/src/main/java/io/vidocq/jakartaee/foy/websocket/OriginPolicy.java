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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The origins allowed to open a WebSocket: the defence against cross-site WebSocket hijacking.
 * Built from the {@code io.vidocq.foy.websocket.allowed-origins} init parameter; the rules are the
 * ones of Chappe's {@code WebSocketOrigins}, so both layers decide alike ({@code OriginParsersAgreementTest}
 * runs both on one corpus of settings and handshakes).
 * <ol>
 *   <li>a handshake without {@code Origin} is allowed (it does not come from a browser);</li>
 *   <li>{@code *} allows every origin;</li>
 *   <li>an {@code Origin} that is not {@code http(s)://host[:port]} is refused, {@code null} among them;</li>
 *   <li>the server's own origin is allowed: same host (ignoring case) and port, a {@code Host} without
 *       port standing for the origin's scheme default. The parsed policy leaves the scheme aside, as
 *       Chappe's does; {@link #requireSameScheme()} makes it decide too: {@code https} on a secure
 *       connection, {@code http} on a cleartext one, a {@code Host} without port then standing for the
 *       default port of the connection's scheme. {@link WebSocketInitializer} applies it unless
 *       {@value #SAME_SCHEME_PARAMETER} is {@code false};</li>
 *   <li>a listed origin is allowed: same scheme, host and port; any other is refused.</li>
 * </ol>
 */
final class OriginPolicy {

    static final String INIT_PARAMETER = "io.vidocq.foy.websocket.allowed-origins";

    /**
     * The context init parameter that turns off {@link #requireSameScheme()}: {@code true} or {@code false}
     * (ignoring case), {@code true} when absent or blank.
     */
    static final String SAME_SCHEME_PARAMETER = "io.vidocq.foy.websocket.require-same-scheme";

    /**
     * The context init parameter through which a runtime that fills {@link #SAME_SCHEME_PARAMETER} from its own
     * configuration says which setting the user writes, so that a refusal for the scheme names that setting.
     */
    static final String SAME_SCHEME_SETTING_NAME_PARAMETER = SAME_SCHEME_PARAMETER + ".setting-name";

    /** {@code host[:port]}: a registered name or an IPv4 address, or an IPv6 literal in brackets. */
    private static final String AUTHORITY = "(\\[[\\da-f:.]+\\]|[a-z\\d._~-]+)(?::(\\d{1,5}))?";

    private static final Pattern ORIGIN = Pattern.compile("(?i)(https?)://" + AUTHORITY);

    private static final Pattern HOST = Pattern.compile("(?i)" + AUTHORITY);

    private static final int MAX_PORT = 65_535;

    /**
     * The context init parameter through which a runtime that fills {@link #INIT_PARAMETER} from its own
     * configuration says which setting the user writes, so the messages name that setting.
     */
    static final String SETTING_NAME_PARAMETER = INIT_PARAMETER + ".setting-name";

    /** An origin with a lower-case scheme and host, and its port: the scheme's default when it has none. */
    private record Origin(String scheme, String host, int port) {
    }

    private final boolean anyOrigin;
    private final List<Origin> listed;
    private final String settingName;
    private final boolean sameScheme;
    private final String schemeSetting;

    private OriginPolicy(boolean anyOrigin, List<Origin> listed, String settingName, boolean sameScheme,
                         String schemeSetting) {
        this.anyOrigin = anyOrigin;
        this.listed = listed;
        this.settingName = settingName;
        this.sameScheme = sameScheme;
        this.schemeSetting = schemeSetting;
    }

    /**
     * The policy of a comma-separated list such as {@code https://admin.example.com, http://localhost:5173}.
     * Entries are trimmed and empty ones ignored; a {@code *} among them allows any origin.
     *
     * @param initParameter the list, or {@code *}; {@code null} or blank gives same-origin only
     * @throws IllegalArgumentException if an entry is neither {@code *} nor {@code http(s)://host[:port]}
     */
    static OriginPolicy parse(String initParameter) {
        return parse(initParameter, null);
    }

    /**
     * Like {@link #parse(String)}, the messages naming {@code settingName}: the setting the user writes
     * when a runtime fills the init parameter from its own configuration.
     *
     * @param settingName the setting to name, stripped; {@code null} or blank gives {@link #INIT_PARAMETER}
     * @throws IllegalArgumentException if the setting name has a control character, or an entry is invalid
     */
    static OriginPolicy parse(String initParameter, String settingName) {
        String name = settingName(settingName, INIT_PARAMETER, SETTING_NAME_PARAMETER);
        if (initParameter == null || initParameter.isBlank()) {
            return new OriginPolicy(false, List.of(), name, false, SAME_SCHEME_PARAMETER);
        }
        boolean star = false;
        var origins = new ArrayList<Origin>();
        for (String raw : initParameter.split(",", -1)) {
            String entry = raw.trim();
            if ("*".equals(entry)) {
                star = true;
            } else if (!entry.isEmpty()) {
                origins.add(requireOrigin(entry, name));
            }
        }
        if (star) {
            return new OriginPolicy(true, List.of(), name, false, SAME_SCHEME_PARAMETER);
        }
        return new OriginPolicy(false, List.copyOf(origins), name, false, SAME_SCHEME_PARAMETER);
    }

    /** {@code raw} stripped, {@code fallback} when blank; a control character is refused, naming {@code parameter}. */
    private static String settingName(String raw, String fallback, String parameter) {
        String name = raw == null || raw.isBlank() ? fallback : raw.strip();
        if (name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid value of the init parameter " + parameter
                    + ": a setting name has no control character");
        }
        return name;
    }

    /**
     * Whether the {@value #SAME_SCHEME_PARAMETER} value keeps {@link #requireSameScheme()} on: the same origin is
     * the same scheme, host and port unless the value is {@code false}.
     *
     * @param value {@code true} or {@code false}, ignoring case and the surrounding characters {@link String#trim()}
     *              removes (as the Vidocq runtime reads its boolean keys); {@code null} or empty once trimmed gives
     *              {@code true}
     * @throws IllegalArgumentException if the value is anything else
     */
    static boolean sameSchemeRequired(String value) {
        if (value == null) {
            return true;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("The context parameter " + SAME_SCHEME_PARAMETER
                    + " is true or false, not " + printable(value));
        };
    }

    /**
     * A policy that allows what this one allows, except the server's own origin on another scheme than the
     * connection's: an {@code http://} origin of the server's host and port is refused on a secure connection,
     * and an {@code https://} one on a cleartext connection. A page served over plain HTTP, which a network
     * attacker can alter, then cannot open a WebSocket to the TLS server of the same host with the user's
     * cookies. Behind a TLS-terminating proxy that forwards over plain HTTP, the request must reach Foy as
     * secure ({@code isSecure()}), from the forwarded scheme of a trusted proxy: else every browser handshake
     * is refused. Listed origins always match their scheme, and {@code *} still allows any. A refusal for the
     * scheme names {@value #SAME_SCHEME_PARAMETER} as the setting that turns the check off. This instance is
     * not changed.
     */
    OriginPolicy requireSameScheme() {
        return requireSameScheme(null);
    }

    /**
     * Like {@link #requireSameScheme()}, a refusal for the scheme naming {@code schemeSetting}: the setting the
     * user writes when a runtime fills {@value #SAME_SCHEME_PARAMETER} from its own configuration.
     *
     * @param schemeSetting the setting to name, stripped; {@code null} or blank gives {@value #SAME_SCHEME_PARAMETER}
     * @throws IllegalArgumentException if the setting name has a control character
     */
    OriginPolicy requireSameScheme(String schemeSetting) {
        return new OriginPolicy(anyOrigin, listed, settingName, true,
                settingName(schemeSetting, SAME_SCHEME_PARAMETER, SAME_SCHEME_SETTING_NAME_PARAMETER));
    }

    /** Whether this policy compares the scheme of the server's own origin with the connection's. */
    boolean requiresSameScheme() {
        return sameScheme;
    }

    /** The setting a refusal for the scheme names as the one that turns the check off. */
    String schemeSetting() {
        return schemeSetting;
    }

    /**
     * Whether this policy refuses the handshake only because of the scheme: it compares the scheme, refuses
     * {@code origin}, and would allow it with the scheme left aside. That is the server's own host and port on
     * the other scheme than the connection's.
     */
    boolean refusesOnlyForTheScheme(String origin, String host, boolean secure) {
        return sameScheme && !allows(origin, host, true, secure) && allows(origin, host, false, false);
    }

    /** The setting the messages name: the init parameter, or the runtime's own key. */
    String settingName() {
        return settingName;
    }

    /**
     * Whether a handshake may open a WebSocket, the scheme left aside: the rule of
     * {@link #allows(String, String, boolean)} without the check of {@link #requireSameScheme()}.
     *
     * @param origin the {@code Origin} header, {@code null} when absent
     * @param host   the {@code Host} header, {@code null} when absent
     */
    boolean allows(String origin, String host) {
        return allows(origin, host, false, false);
    }

    /**
     * Whether a handshake that arrived on a secure or a cleartext connection may open a WebSocket. {@code secure}
     * decides only when {@link #requiresSameScheme()}.
     *
     * @param origin the {@code Origin} header, {@code null} when absent
     * @param host   the {@code Host} header, {@code null} when absent
     * @param secure the request's {@code isSecure()}
     */
    boolean allows(String origin, String host, boolean secure) {
        return allows(origin, host, sameScheme, secure);
    }

    private boolean allows(String origin, String host, boolean checkScheme, boolean secure) {
        if (origin == null || anyOrigin) {
            return true;
        }
        Origin parsed = parseOrigin(origin);
        if (parsed == null) {
            return false;
        }
        boolean serverOrigin;
        if (checkScheme) {
            String connectionScheme = secure ? "https" : "http";
            serverOrigin = connectionScheme.equals(parsed.scheme()) && isServerOrigin(parsed, host, connectionScheme);
        } else {
            // A Host without a port stands for 443 on a secure connection, whatever the origin's scheme: a page served
            // over plain HTTP from the same host is not the origin of a TLS server (as Chappe's WebSocketOrigins).
            serverOrigin = isServerOrigin(parsed, host, secure ? "https" : parsed.scheme());
        }
        return serverOrigin || listed.contains(parsed);
    }

    /** Whether every origin is allowed. */
    boolean allowsAny() {
        return anyOrigin;
    }

    /**
     * Whether {@code host} is {@code host[:port]}, as a {@code Host} header must be (RFC 9112 section
     * 3.2): a registered name or an IPv4 address, or an IPv6 literal in brackets, and a port up to 65535.
     */
    static boolean isAuthority(String host) {
        return host != null && authority(host) != null;
    }

    private static Origin requireOrigin(String entry, String settingName) {
        Origin origin = parseOrigin(entry);
        if (origin == null) {
            throw new IllegalArgumentException("Invalid WebSocket origin '" + printable(entry)
                    + "': expected http(s)://host[:port] or * (in " + settingName + ")");
        }
        return origin;
    }

    /** {@code value} as an origin, or {@code null} when it is not {@code http(s)://host[:port]}. */
    private static Origin parseOrigin(String value) {
        Matcher m = ORIGIN.matcher(value);
        if (!m.matches()) {
            return null;
        }
        String scheme = m.group(1).toLowerCase(Locale.ROOT);
        int port = m.group(3) == null ? defaultPort(scheme) : Integer.parseInt(m.group(3));
        return port > MAX_PORT ? null : new Origin(scheme, m.group(2).toLowerCase(Locale.ROOT), port);
    }

    /**
     * Whether {@code origin} is the server's: the host of {@code host}, and its port or the default port of
     * {@code portlessScheme}: {@code https} on a secure connection, else the origin's own scheme by default, the
     * connection's when the scheme must match.
     */
    private static boolean isServerOrigin(Origin origin, String host, String portlessScheme) {
        Matcher m = host == null ? null : authority(host);
        if (m == null) {
            return false;
        }
        int port = m.group(2) == null ? defaultPort(portlessScheme) : Integer.parseInt(m.group(2));
        return origin.host().equalsIgnoreCase(m.group(1)) && origin.port() == port;
    }

    /** The match of {@code host} as {@code host[:port]}, {@code null} when it is not one or its port is above 65535. */
    private static Matcher authority(String host) {
        Matcher m = HOST.matcher(host);
        return m.matches() && (m.group(2) == null || Integer.parseInt(m.group(2)) <= MAX_PORT) ? m : null;
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    /** {@code s} quoted, with every char outside printable ASCII escaped as {@code \}{@code uXXXX}. */
    static String printable(String s) {
        var sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0, len = s.length(); i < len; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c <= 0x7E) {
                sb.append(c);
            } else {
                sb.append(String.format("\\u%04X", (int) c));
            }
        }
        return sb.append('"').toString();
    }
}
