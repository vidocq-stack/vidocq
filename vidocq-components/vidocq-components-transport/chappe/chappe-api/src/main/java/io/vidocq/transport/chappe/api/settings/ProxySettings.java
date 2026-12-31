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

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import io.vidocq.transport.chappe.api.Handler;

/**
 * The reverse proxies of a listener: who is trusted to say where a request comes from, and in which headers.
 *
 * <ul>
 *   <li>{@value #TRUSTED_KEY} — the addresses and CIDR ranges of the proxies, comma-separated
 *       ({@code 10.0.0.0/8, ::1}). Unset, the default: nobody is trusted and no header is read, since any client
 *       can write them.</li>
 *   <li>{@value #HEADERS_KEY} — {@code forwarded}, the default, reads the {@code Forwarded} header of RFC 7239;
 *       {@code x-forwarded} reads {@code X-Forwarded-For}, {@code X-Forwarded-Proto}, {@code X-Forwarded-Host} and
 *       {@code X-Forwarded-Port}. One style is read, never both: a proxy that writes one passes the other through
 *       as the client sent it.</li>
 * </ul>
 *
 * <p>The keys are those of {@value #HTTP_PREFIX} for the {@value ListenerSettings#DEFAULT} listener and the
 * {@value ListenerSettings#HTTPS} one, which serve the same mounts, and of
 * {@code listener.<name>.proxy.} for any other listener.
 *
 * @param trusted the proxies whose headers are read
 * @param style   the headers they write
 */
record ProxySettings(TrustedProxies trusted, Style style) {

    /** The keys of the {@value ListenerSettings#DEFAULT} and {@value ListenerSettings#HTTPS} listeners. */
    static final String HTTP_PREFIX = "http.proxy.";

    static final String TRUSTED_KEY = "trusted";
    static final String HEADERS_KEY = "headers";

    private static final List<String> KEYS = List.of(TRUSTED_KEY, HEADERS_KEY);

    /** The headers a trusted proxy writes. */
    enum Style {
        /** The {@code Forwarded} header of RFC 7239. */
        FORWARDED("forwarded", ForwardedHeader.NAME),
        /** The {@code X-Forwarded-*} headers. */
        X_FORWARDED("x-forwarded", "X-Forwarded-*");

        private final String value;
        private final String headers;

        Style(String value, String headers) {
            this.value = value;
            this.headers = headers;
        }

        /** The headers read, as the startup report names them. */
        String headers() {
            return headers;
        }

        static Style read(String key, String raw) {
            for (Style style : values()) {
                if (style.value.equals(raw.toLowerCase(Locale.ROOT))) {
                    return style;
                }
            }
            throw new IllegalArgumentException(key + " is one of forwarded, x-forwarded, got '" + raw + "'");
        }
    }

    /**
     * Reads the proxies of a listener.
     *
     * @param listenerName the name of the listener
     * @return the settings, empty when the listener trusts no proxy
     * @throws IllegalArgumentException as {@link #read}, or when a key of
     *         {@code listener.<name>.proxy.} is set for the {@value ListenerSettings#DEFAULT} or the
     *         {@value ListenerSettings#HTTPS} listener, whose keys are those of {@value #HTTP_PREFIX}
     */
    static Optional<ProxySettings> ofListener(ChappeSettings settings, String listenerName) {
        String prefix = TlsConfiguration.LISTENER_PREFIX + listenerName + ".proxy.";
        if (!ListenerSettings.DEFAULT.equals(listenerName) && !ListenerSettings.HTTPS.equals(listenerName)) {
            return read(settings, prefix);
        }
        List<String> set = TlsMaterial.keysSet(settings, prefix, KEYS);
        if (!set.isEmpty()) {
            throw new IllegalArgumentException(TlsMaterial.named(settings, set) + " set, but the proxies of the "
                    + ListenerSettings.DEFAULT + " and " + ListenerSettings.HTTPS + " listeners are those of "
                    + settings.name(HTTP_PREFIX) + "*");
        }
        return read(settings, HTTP_PREFIX);
    }

    /**
     * Reads the keys of {@code prefix}, such as {@value #HTTP_PREFIX}.
     *
     * @return the settings, empty when no key of the prefix is set
     * @throws IllegalArgumentException naming the key, when a key is unknown or invalid, or {@value #HEADERS_KEY}
     *         is set without {@value #TRUSTED_KEY}
     */
    static Optional<ProxySettings> read(ChappeSettings settings, String prefix) {
        List<String> set = TlsMaterial.keysSet(settings, prefix, KEYS);
        if (set.isEmpty()) {
            return Optional.empty();
        }
        for (String name : set) {
            if (!KEYS.contains(name.substring(prefix.length()))) {
                throw new IllegalArgumentException(settings.name(name) + " is not a key of the trusted proxies: "
                        + settings.name(prefix + TRUSTED_KEY) + ", " + settings.name(prefix + HEADERS_KEY));
            }
        }
        Optional<String> trusted = TlsMaterial.value(settings, prefix + TRUSTED_KEY);
        if (trusted.isEmpty()) {
            throw new IllegalArgumentException(settings.name(prefix + HEADERS_KEY) + " set, but no "
                    + settings.name(prefix + TRUSTED_KEY)
                    + ": the headers are read from the proxies it lists, such as 10.0.0.0/8, ::1");
        }
        Style style = TlsMaterial.value(settings, prefix + HEADERS_KEY)
                .map(raw -> Style.read(settings.name(prefix + HEADERS_KEY), raw))
                .orElse(Style.FORWARDED);
        return Optional.of(
                new ProxySettings(TrustedProxies.parse(settings.name(prefix + TRUSTED_KEY), trusted.get()), style));
    }

    /** What the startup report says: {@code Forwarded from 10.0.0.0/8, ::1}. */
    String describe() {
        return style.headers() + " from " + trusted.describe();
    }

    /** {@code next}, which sees each request as its client sent it to the first trusted proxy. */
    Handler apply(Handler next) {
        return new ForwardedRequests(this, next);
    }
}
