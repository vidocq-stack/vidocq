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
package io.vidocq.transport.chappe.websocket;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;

/**
 * The origins allowed to open the native WebSocket routes ({@link WebSocketRoutes}): the
 * defence against cross-site WebSocket hijacking, where a page of another site opens a WebSocket
 * that the browser authenticates with the user's cookies.
 * <p>
 * {@link #allows} decides, in this order:
 * <ol>
 *   <li>a handshake without {@code Origin} is allowed: it does not come from a browser, and
 *       hijacking needs one;</li>
 *   <li>{@link #any()} allows every origin;</li>
 *   <li>an {@code Origin} that is not {@code http(s)://host[:port]} is refused: the {@code null}
 *       origin of a sandboxed page or of a {@code file:} document among them;</li>
 *   <li>the server's own origin is allowed: the same host, ignoring case, the same port, and the
 *       scheme of the connection, {@code https} on a secure connection and {@code http} on a
 *       cleartext one. A {@code Host} without a port stands for the origin's scheme default. The
 *       policies this class builds ({@link #sameOrigin()}, the default of a route built with this
 *       API, and {@link #parse}) compare the scheme: a page served over plain HTTP, which anyone on
 *       the network path can alter, cannot open a WebSocket of the TLS server of the same host. A
 *       server behind a TLS-terminating proxy that is not declared trusted receives every browser
 *       handshake as an {@code https} origin on a cleartext connection: either declare the proxy
 *       trusted, so that the request it forwards as {@code https} is
 *       {@linkplain Request#isSecure() secure}, or call {@link #hostAndPortOnly()}, which compares
 *       the host and the port only. The Vidocq runtime applies the same default to its native
 *       routes ({@code vidocq.websocket.require-same-scheme}), and Foy to its Jakarta WebSocket
 *       endpoints;</li>
 *   <li>a {@linkplain #parse listed} origin is allowed: the same scheme, host and port;</li>
 *   <li>any other origin is refused.</li>
 * </ol>
 * Instances are immutable.
 */
public final class WebSocketOrigins {

    /** {@code host[:port]}: a registered name or an IPv4 address, or an IPv6 literal in brackets. */
    private static final String AUTHORITY = "(\\[[\\da-f:.]+\\]|[a-z\\d._~-]+)(?::(\\d{1,5}))?";

    private static final Pattern ORIGIN = Pattern.compile("(?i)(https?)://" + AUTHORITY);

    private static final Pattern HOST = Pattern.compile("(?i)" + AUTHORITY);

    private static final int MAX_PORT = 65_535;

    /** The setting the refusal WARNING names when the caller did not say which one configured the policy. */
    private static final String DEFAULT_SETTING = "WebSocketRoutes.webSocket(pattern, handler, origins)";

    /** The switch a refusal for the scheme names when the caller did not say which setting turned the check on. */
    private static final String DEFAULT_SCHEME_SETTING = "WebSocketOrigins.hostAndPortOnly()";

    private static final WebSocketOrigins SAME_ORIGIN =
            new WebSocketOrigins(false, List.of(), DEFAULT_SETTING, true, DEFAULT_SCHEME_SETTING);

    private static final WebSocketOrigins ANY =
            new WebSocketOrigins(true, List.of(), DEFAULT_SETTING, false, DEFAULT_SCHEME_SETTING);

    /** An origin with a lower-case scheme and host, and its port: the scheme's default when it has none. */
    private record Origin(String scheme, String host, int port) {

        @Override
        public String toString() {
            return port == defaultPort(scheme) ? scheme + "://" + host : scheme + "://" + host + ":" + port;
        }
    }

    private final boolean anyOrigin;
    private final List<Origin> listed;
    private final String setting;
    private final boolean sameScheme;
    private final String schemeSetting;

    private WebSocketOrigins(
            boolean anyOrigin, List<Origin> listed, String setting, boolean sameScheme, String schemeSetting) {
        this.anyOrigin = anyOrigin;
        this.listed = listed;
        this.setting = setting;
        this.sameScheme = sameScheme;
        this.schemeSetting = schemeSetting;
    }

    /**
     * The default: the server's own origin only, on the scheme of the connection, and handshakes
     * without {@code Origin}. {@link #hostAndPortOnly()} compares the host and the port only.
     */
    public static WebSocketOrigins sameOrigin() {
        return SAME_ORIGIN;
    }

    /** Every origin: the protection is off. */
    public static WebSocketOrigins any() {
        return ANY;
    }

    /**
     * The server's own origin plus the origins of a comma-separated list, for example
     * {@code https://admin.example.com, http://localhost:5173}. Entries are trimmed and empty ones
     * ignored; a {@code *} among them gives {@link #any()}. The server's own origin is compared as
     * {@link #sameOrigin()} does, scheme included.
     *
     * @param list the origins, or {@code *}; {@code null} or blank gives {@link #sameOrigin()}
     * @throws IllegalArgumentException if an entry is neither {@code *} nor {@code http(s)://host[:port]}:
     *         another scheme, a path, a query, a fragment, user info, or no host
     */
    public static WebSocketOrigins parse(String list) {
        if (list == null || list.isBlank()) {
            return SAME_ORIGIN;
        }
        boolean star = false;
        var origins = new ArrayList<Origin>();
        for (String raw : list.split(",", -1)) {
            String entry = raw.trim();
            if ("*".equals(entry)) {
                star = true;
            } else if (!entry.isEmpty()) {
                origins.add(requireOrigin(entry));
            }
        }
        if (star) {
            return ANY;
        }
        return origins.isEmpty()
                ? SAME_ORIGIN
                : new WebSocketOrigins(false, List.copyOf(origins), DEFAULT_SETTING, true, DEFAULT_SCHEME_SETTING);
    }

    /** The origins a WebSocket handshake may come from, besides the server's own. */
    public static final String ALLOWED_ORIGINS_KEY = "websocket.allowed-origins";

    /** {@code true}, the default, makes the server's own origin match the scheme of the connection. */
    public static final String REQUIRE_SAME_SCHEME_KEY = "websocket.require-same-scheme";

    /**
     * The policy of {@code settings}: {@value #ALLOWED_ORIGINS_KEY}, as {@link #parse(String)} reads it, the server's
     * own origin only when unset; and {@value #REQUIRE_SAME_SCHEME_KEY}, {@code true} or {@code false} ignoring case,
     * {@code true} when unset or blank, {@code false} giving {@link #hostAndPortOnly()}. A refusal names the key that
     * configured it.
     *
     * @throws IllegalArgumentException naming the key, when a value is invalid
     */
    public static WebSocketOrigins read(ChappeSettings settings) {
        String key = settings.name(ALLOWED_ORIGINS_KEY);
        WebSocketOrigins origins;
        try {
            origins = parse(settings.value(ALLOWED_ORIGINS_KEY).orElse(null)).configuredBy(key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(key + " is invalid: " + e.getMessage(), e);
        }
        String raw = settings.value(REQUIRE_SAME_SCHEME_KEY).map(String::trim).orElse("");
        boolean sameScheme =
                switch (raw.toLowerCase(Locale.ROOT)) {
                    case "", "true" -> true;
                    case "false" -> false;
                    default ->
                        throw new IllegalArgumentException(
                                settings.name(REQUIRE_SAME_SCHEME_KEY) + " is true or false, got '" + raw + "'");
                };
        return sameScheme
                ? origins.requireSameScheme(settings.name(REQUIRE_SAME_SCHEME_KEY))
                : origins.hostAndPortOnly();
    }

    /**
     * Whether a handshake may open a WebSocket, the scheme left aside: the rule of
     * {@link #allows(String, String, boolean)} without the scheme check of
     * {@link #requireSameScheme()}, which needs to know the connection.
     *
     * @param origin the handshake's {@code Origin} header, {@code null} when it has none
     * @param host the handshake's {@code Host} header, {@code null} when it has none
     */
    public boolean allows(String origin, String host) {
        return allows(origin, host, false, false);
    }

    /**
     * Whether a handshake that arrived on a secure or a cleartext connection may open a WebSocket.
     * This is the rule the native WebSocket routes apply, with {@code secure} the request's
     * {@link Request#isSecure()}: {@code true} for TLS, or for a request a trusted proxy forwarded
     * as {@code https}. {@code secure} decides only when {@link #requiresSameScheme()}: the
     * server's own origin must then be {@code https} on a secure connection and {@code http} on a
     * cleartext one.
     *
     * @param origin the handshake's {@code Origin} header, {@code null} when it has none
     * @param host the handshake's {@code Host} header, {@code null} when it has none
     * @param secure whether the handshake arrived on a secure connection
     */
    public boolean allows(String origin, String host, boolean secure) {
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
        boolean serverScheme = !checkScheme || "https".equals(parsed.scheme()) == secure;
        return (serverScheme && isServerOrigin(parsed, host)) || listed.contains(parsed);
    }

    /**
     * A policy that allows what this one allows, and compares the scheme of the server's own origin with the
     * connection's: an {@code http://} origin of the server's host and port is refused on a secure connection, and
     * an {@code https://} one on a cleartext connection. This is what {@link #sameOrigin()} and {@link #parse}
     * already do; the method turns the check back on after {@link #hostAndPortOnly()}, and
     * {@link #requireSameScheme(String)} names a setting in the refusal {@code WARNING}. The
     * {@linkplain #parse listed} origins always match their scheme, and {@link #any()} stays {@link #any()}. This
     * instance is not changed.
     */
    public WebSocketOrigins requireSameScheme() {
        return new WebSocketOrigins(anyOrigin, listed, setting, true, DEFAULT_SCHEME_SETTING);
    }

    /**
     * A policy that allows what this one allows, except that the server's own origin is compared by host and port
     * only, whatever the scheme of the connection: an {@code https://} origin reaches a server listening on plain
     * HTTP, and an {@code http://} one of the same host and port reaches a TLS server.
     * <p>
     * Use it for a server behind a TLS-terminating proxy that is not declared trusted, where every browser
     * handshake is an {@code https://} origin on a cleartext connection. It lets a page served over plain HTTP from
     * the same host and port open a WebSocket of a TLS server with the user's cookies: where the server can declare
     * the proxy trusted, so that the request it forwards as {@code https} is {@linkplain Request#isSecure() secure},
     * keep the default. The Vidocq runtime offers it as {@code vidocq.websocket.require-same-scheme=false}. The
     * {@linkplain #parse listed} origins always match their scheme, and {@link #any()} stays {@link #any()}. This
     * instance is not changed.
     */
    public WebSocketOrigins hostAndPortOnly() {
        return new WebSocketOrigins(anyOrigin, listed, setting, false, schemeSetting);
    }

    /**
     * Like {@link #requireSameScheme()}, the {@code WARNING} of a handshake refused for its scheme
     * naming {@code setting} as the switch of the check: the configuration key a caller that reads
     * it from configuration offers to turn it off. This instance is not changed.
     *
     * @param setting the name of that setting; stripped, with no ISO control character
     * @throws NullPointerException if {@code setting} is {@code null}
     * @throws IllegalArgumentException if {@code setting} is blank or holds an ISO control character
     */
    public WebSocketOrigins requireSameScheme(String setting) {
        return new WebSocketOrigins(anyOrigin, listed, this.setting, true, settingName(setting));
    }

    /** Whether this policy compares the scheme of the server's own origin: the default, not {@link #hostAndPortOnly()}. */
    public boolean requiresSameScheme() {
        return sameScheme;
    }

    /**
     * Whether this policy refuses the handshake only because of the scheme: it compares the
     * scheme, refuses {@code origin}, and would allow it with the scheme left aside.
     */
    boolean refusesOnlyForTheScheme(String origin, String host, boolean secure) {
        return sameScheme && !allows(origin, host, true, secure) && allows(origin, host, false, false);
    }

    /** The switch a refusal for the scheme names: {@code WebSocketOrigins.requireSameScheme()}, or a setting. */
    String schemeSetting() {
        return schemeSetting;
    }

    /**
     * What turns the scheme check off, for the refusal {@code WARNING}: {@code <setting>=false} for a named setting,
     * else {@code WebSocketOrigins.hostAndPortOnly()}.
     */
    String schemeSwitch() {
        return DEFAULT_SCHEME_SETTING.equals(schemeSetting) ? DEFAULT_SCHEME_SETTING : schemeSetting + "=false";
    }

    /** Whether this policy allows every origin: {@link #any()}, or a {@link #parse parsed} list holding {@code *}. */
    public boolean allowsAny() {
        return anyOrigin;
    }

    /**
     * A policy that allows exactly what this one allows, and whose refusal {@code WARNING} names
     * {@code setting} as the place to allow an origin. By default the warning names
     * {@code WebSocketRoutes.webSocket(pattern, handler, origins)}, a Java API that a caller who reads its origins from
     * configuration never calls: name the configuration key instead.
     * <pre>{@code
     * WebSocketOrigins.parse(config.get("app.ws.origins")).configuredBy("app.ws.origins")
     * }</pre>
     * This instance is not changed.
     *
     * @param setting the name of the setting the origins come from; stripped. It is a
     *        developer-supplied identifier written to the log as is, so it holds no ISO control
     *        character (line break, tab, DEL...)
     * @throws NullPointerException if {@code setting} is {@code null}
     * @throws IllegalArgumentException if {@code setting} is blank or holds an ISO control character
     */
    public WebSocketOrigins configuredBy(String setting) {
        return new WebSocketOrigins(anyOrigin, listed, settingName(setting), sameScheme, schemeSetting);
    }

    /** {@code setting} stripped, refused when {@code null}, blank or holding an ISO control character. */
    private static String settingName(String setting) {
        String name = Objects.requireNonNull(setting, "setting").strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("The setting name must not be blank");
        }
        if (name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("The setting name must not hold a control character");
        }
        return name;
    }

    /** The name of the setting this policy was configured by, for the refusal warning. */
    String setting() {
        return setting;
    }

    @Override
    public String toString() {
        if (anyOrigin) {
            return "WebSocketOrigins[*]";
        }
        var text = new StringBuilder("WebSocketOrigins[same origin");
        if (sameScheme) {
            text.append(" and scheme");
        }
        listed.forEach(origin -> text.append(", ").append(origin));
        return text.append(']').toString();
    }

    private static Origin requireOrigin(String entry) {
        Origin origin = parseOrigin(entry);
        if (origin == null) {
            throw new IllegalArgumentException("Invalid WebSocket origin '" + HeaderFields.printable(entry)
                    + "': expected http(s)://host[:port] or *");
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

    /** Whether {@code origin} is the server's: the host of {@code host}, and its port or the origin's scheme default. */
    private static boolean isServerOrigin(Origin origin, String host) {
        if (host == null) {
            return false;
        }
        Matcher m = HOST.matcher(host);
        if (!m.matches()) {
            return false;
        }
        int port = m.group(2) == null ? defaultPort(origin.scheme()) : Integer.parseInt(m.group(2));
        return origin.host().equalsIgnoreCase(m.group(1)) && origin.port() == port;
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }
}
