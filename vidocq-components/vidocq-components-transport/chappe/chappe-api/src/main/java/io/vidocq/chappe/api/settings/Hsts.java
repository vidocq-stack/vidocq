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
package io.vidocq.chappe.api.settings;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import io.vidocq.chappe.api.Body;
import io.vidocq.chappe.api.ConnectionUpgrade;
import io.vidocq.chappe.api.GrpcDispatch;
import io.vidocq.chappe.api.GrpcWebDispatch;
import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.api.WebSocketUpgrade;

/**
 * HTTP Strict Transport Security (RFC 6797) of a TLS listener: the {@code Strict-Transport-Security} header it adds
 * to every response, read from {@code https.hsts.*} for the {@value ListenerSettings#HTTPS} listener and from
 * {@code listener.<name>.hsts.*} for a listener of the configuration with key material of its own.
 *
 * <ul>
 *   <li>{@value #MAX_AGE_KEY} — an ISO-8601 duration, such as {@code P365D}, sent in seconds; unset, no header.
 *       HSTS is off by default: a browser keeps it for the whole max-age, so a host that goes back to plain HTTP
 *       is unreachable for its users until then; {@code PT0S} tells the browsers to forget it.</li>
 *   <li>{@value #INCLUDE_SUB_DOMAINS_KEY} — {@code true} adds {@code includeSubDomains} (default {@code false}).</li>
 *   <li>{@value #PRELOAD_KEY} — {@code true} adds {@code preload} (default {@code false}); it needs
 *       {@value #INCLUDE_SUB_DOMAINS_KEY} and a max-age of at least one year, which the preload lists ask for.</li>
 * </ul>
 *
 * <p>Only a TLS listener sends it: a browser ignores the header over plain HTTP (RFC 6797 section 7.2). A response
 * that already carries the header, set by the application, is left as it is, and so is a response that hands the
 * connection or the stream over (WebSocket, upgrade, gRPC). On a TLS listener that trusts proxies
 * ({@link ProxySettings}), the response to a request a trusted proxy forwarded as {@code http} carries none
 * either: its client reads it over plain HTTP.
 *
 * @param maxAge            how long a browser remembers to reach the host over HTTPS only
 * @param includeSubDomains whether the sub-domains of the host are reached over HTTPS only too
 * @param preload           whether the host asks to be on the preload lists of the browsers
 */
record Hsts(Duration maxAge, boolean includeSubDomains, boolean preload) {

    static final String STRICT_TRANSPORT_SECURITY = "Strict-Transport-Security";
    static final String MAX_AGE_KEY = "max-age";
    static final String INCLUDE_SUB_DOMAINS_KEY = "include-sub-domains";
    static final String PRELOAD_KEY = "preload";

    /** The shortest max-age the preload lists accept. */
    static final Duration ONE_YEAR = Duration.ofDays(365);

    /** The keys of an HSTS prefix, without it. */
    static final List<String> KEYS = List.of(MAX_AGE_KEY, INCLUDE_SUB_DOMAINS_KEY, PRELOAD_KEY);

    /**
     * Reads the HSTS keys of {@code prefix}, such as {@code https.hsts.}.
     *
     * @return the settings, empty when no key of the prefix is set
     * @throws IllegalArgumentException naming the key, when a key is unknown or invalid, a flag is set without a
     *         max-age, or {@value #PRELOAD_KEY} is asked without {@value #INCLUDE_SUB_DOMAINS_KEY} and a one-year
     *         max-age
     */
    static Optional<Hsts> read(ChappeSettings settings, String prefix) {
        List<String> set = TlsMaterial.keysSet(settings, prefix, KEYS);
        if (set.isEmpty()) {
            return Optional.empty();
        }
        for (String name : set) {
            if (!KEYS.contains(name.substring(prefix.length()))) {
                throw new IllegalArgumentException(settings.name(name) + " is not a key of HSTS: "
                        + settings.name(prefix + MAX_AGE_KEY) + ", " + settings.name(prefix + INCLUDE_SUB_DOMAINS_KEY)
                        + ", " + settings.name(prefix + PRELOAD_KEY));
            }
        }
        Optional<String> rawMaxAge = TlsMaterial.value(settings, prefix + MAX_AGE_KEY);
        if (rawMaxAge.isEmpty()) {
            throw new IllegalArgumentException(TlsMaterial.named(settings, set) + " set, but no "
                    + settings.name(prefix + MAX_AGE_KEY)
                    + ": HSTS is sent once it has a max-age, such as P365D");
        }
        Duration maxAge = maxAge(settings.name(prefix + MAX_AGE_KEY), rawMaxAge.get());
        boolean includeSubDomains = flag(settings, prefix + INCLUDE_SUB_DOMAINS_KEY);
        boolean preload = flag(settings, prefix + PRELOAD_KEY);
        if (preload && !includeSubDomains) {
            throw new IllegalArgumentException(
                    settings.name(prefix + PRELOAD_KEY) + " needs " + settings.name(prefix + INCLUDE_SUB_DOMAINS_KEY)
                            + "=true, as the preload lists of the browsers do");
        }
        if (preload && maxAge.compareTo(ONE_YEAR) < 0) {
            throw new IllegalArgumentException(settings.name(prefix + PRELOAD_KEY) + " needs a "
                    + settings.name(prefix + MAX_AGE_KEY)
                    + " of at least one year (P365D), as the preload lists of the browsers do, got '"
                    + rawMaxAge.get() + "'");
        }
        return Optional.of(new Hsts(maxAge, includeSubDomains, preload));
    }

    private static Duration maxAge(String key, String raw) {
        try {
            Duration maxAge = Duration.parse(raw);
            if (!maxAge.isNegative()) {
                return maxAge;
            }
        } catch (DateTimeParseException _) {
            // reported below
        }
        throw new IllegalArgumentException(
                key + " is an ISO-8601 duration, zero or more, such as P365D or PT1H," + " got '" + raw + "'");
    }

    /**
     * The boolean value of {@code key}: {@code true} or {@code false}, ignoring case; {@code false} when absent or
     * blank.
     *
     * @throws IllegalArgumentException naming the key, for any other value
     */
    static boolean flag(ChappeSettings settings, String key) {
        return flag(settings, key, false);
    }

    /**
     * The boolean value of {@code key}: {@code true} or {@code false}, ignoring case; {@code absent} when absent or
     * blank.
     *
     * @throws IllegalArgumentException naming the key, for any other value
     */
    static boolean flag(ChappeSettings settings, String key, boolean absent) {
        Optional<String> raw = TlsMaterial.value(settings, key);
        if (raw.isEmpty()) {
            return absent;
        }
        return switch (raw.get().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default ->
                throw new IllegalArgumentException(settings.name(key) + " is true or false, got '" + raw.get() + "'");
        };
    }

    /** The value of the header: {@code max-age=31536000; includeSubDomains; preload}. */
    String header() {
        return "max-age=" + maxAge.toSeconds() + (includeSubDomains ? "; includeSubDomains" : "")
                + (preload ? "; preload" : "");
    }

    /** {@code next}, whose responses carry the header unless they have one already. */
    Handler apply(Handler next) {
        String value = header();
        return request -> {
            Response response = next.handle(request);
            // false on a TLS listener only for a request a trusted proxy forwarded as http
            return request.isSecure() ? withHeader(response, value) : response;
        };
    }

    private static Response withHeader(Response response, String value) {
        if (response == null || handsOver(response) || response.headers().contains(STRICT_TRANSPORT_SECURITY)) {
            return response;
        }
        Headers.Builder headers = Headers.builder();
        for (Headers.Entry e : response.headers()) {
            headers.add(e.name(), e.value());
        }
        headers.add(STRICT_TRANSPORT_SECURITY, value);
        return new WithHeaders(response, headers.build());
    }

    /** Whether the transport hands the connection or the stream over instead of writing the response as such. */
    private static boolean handsOver(Response response) {
        return response instanceof WebSocketUpgrade
                || response instanceof ConnectionUpgrade
                || response instanceof GrpcDispatch
                || response instanceof GrpcWebDispatch;
    }

    /**
     * {@code original} with other headers. The body and the trailers are still asked of {@code original}, the
     * trailers once the body has been read: trailers computed from the body survive.
     */
    private record WithHeaders(Response original, Headers headers) implements Response {

        @Override
        public StatusCode status() {
            return original.status();
        }

        @Override
        public Body body() {
            return original.body();
        }

        @Override
        public Headers trailers() {
            return original.trailers();
        }
    }
}
