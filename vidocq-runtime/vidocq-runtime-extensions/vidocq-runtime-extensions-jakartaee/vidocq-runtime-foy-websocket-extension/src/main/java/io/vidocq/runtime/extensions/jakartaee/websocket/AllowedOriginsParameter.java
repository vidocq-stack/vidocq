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
package io.vidocq.runtime.extensions.jakartaee.websocket;

import io.vidocq.transport.chappe.websocket.WebSocketOrigins;
import io.vidocq.runtime.extensions.jakartaee.foy.spi.ServletInitParameters;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Gives Foy the allowed origins of {@value FoyWebSocketExtension#ORIGINS_KEY}, only when the key is set, and always
 * the name of that key, so that a refused handshake logs the setting the Vidocq user writes rather than Foy's init
 * parameter. The Servlet extension starts before the Chappe web server extension, so Foy would be the first to refuse
 * a malformed value, naming its own init parameter: the key's syntax is checked here, with the parser the Chappe
 * extension applies to the native WebSocket upgrade, and the failure names the key. Likewise
 * {@value FoyWebSocketExtension#SAME_SCHEME_KEY}, when set, is checked here and given to Foy as {@code true} or
 * {@code false}; absent, Foy compares the scheme, as the Chappe web server extension does. Foy is always told the
 * name of that key, so that a handshake refused for its scheme names the key that turns the check off.
 */
public final class AllowedOriginsParameter implements ServletInitParameters {

    /** The init parameter of {@code foy-websocket}, with the syntax of the key. */
    static final String FOY_PARAMETER = "io.vidocq.foy.websocket.allowed-origins";

    /** The init parameter of {@code foy-websocket} that names the setting its refusals and errors point to. */
    static final String FOY_SETTING_NAME_PARAMETER = FOY_PARAMETER + ".setting-name";

    /** The init parameter of {@code foy-websocket} that makes the server's own origin match the connection's scheme. */
    static final String FOY_SAME_SCHEME_PARAMETER = "io.vidocq.foy.websocket.require-same-scheme";

    /** The init parameter of {@code foy-websocket} that names the setting a refusal for the scheme points to. */
    static final String FOY_SAME_SCHEME_SETTING_NAME_PARAMETER = FOY_SAME_SCHEME_PARAMETER + ".setting-name";

    @Override
    public Map<String, String> initParameters(VidocqConfig config) {
        var parameters = new HashMap<String, String>();
        parameters.put(FOY_SETTING_NAME_PARAMETER, FoyWebSocketExtension.ORIGINS_KEY);
        parameters.put(FOY_SAME_SCHEME_SETTING_NAME_PARAMETER, FoyWebSocketExtension.SAME_SCHEME_KEY);
        config.getValue(FoyWebSocketExtension.ORIGINS_KEY, String.class)
                .map(AllowedOriginsParameter::checked)
                .ifPresent(origins -> parameters.put(FOY_PARAMETER, origins));
        sameScheme(config).ifPresent(required -> parameters.put(FOY_SAME_SCHEME_PARAMETER, required.toString()));
        return Map.copyOf(parameters);
    }

    /** Whether {@value FoyWebSocketExtension#SAME_SCHEME_KEY} is {@code true}; absent or blank is {@code true}. */
    static boolean sameSchemeRequired(VidocqConfig config) {
        return sameScheme(config).orElse(Boolean.TRUE);
    }

    /**
     * The value of {@value FoyWebSocketExtension#SAME_SCHEME_KEY}, {@code true} or {@code false} ignoring case,
     * empty when absent or empty once trimmed. It is trimmed as the Chappe web server extension trims the same key
     * ({@link String#trim()}), so that both read one value alike.
     *
     * @throws IllegalArgumentException naming the key, for any other value: the start stops
     */
    private static Optional<Boolean> sameScheme(VidocqConfig config) {
        Optional<String> raw = config.getValue(FoyWebSocketExtension.SAME_SCHEME_KEY, String.class)
                .map(String::trim).filter(v -> !v.isEmpty());
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        return switch (raw.get().toLowerCase(Locale.ROOT)) {
            case "true" -> Optional.of(Boolean.TRUE);
            case "false" -> Optional.of(Boolean.FALSE);
            default -> throw new IllegalArgumentException(FoyWebSocketExtension.SAME_SCHEME_KEY
                    + " is true or false, got '" + raw.get() + "'");
        };
    }

    private static String checked(String origins) {
        try {
            WebSocketOrigins.parse(origins);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(FoyWebSocketExtension.ORIGINS_KEY + " is invalid: " + e.getMessage(), e);
        }
        return origins;
    }
}
