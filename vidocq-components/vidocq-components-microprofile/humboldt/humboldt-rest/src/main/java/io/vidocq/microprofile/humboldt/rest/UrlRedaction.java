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
package io.vidocq.microprofile.humboldt.rest;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the spans record of a URL. A query string carries credentials in many protocols (an OAuth {@code code}, an
 * {@code access_token}, an API key, the signature of a signed URL), and a span goes to every reader of the tracing
 * backend and of the collector path, so the value of such a parameter is replaced by {@value #REDACTED}, as the
 * OpenTelemetry HTTP conventions ask, and the user information of a URL is dropped.
 *
 * <p>The parameters are found by name, case-insensitively and after percent-decoding: the names of the OpenTelemetry
 * conventions ({@code AWSAccessKeyId}, {@code Signature}, {@code sig}, {@code X-Goog-Signature}) and the names listed
 * in {@link #DEFAULT_KEYS}, plus the comma-separated names of the system property {@value #KEYS_PROPERTY}.</p>
 */
final class UrlRedaction {

    /** What takes the place of the value of a parameter that usually holds a credential. */
    static final String REDACTED = "REDACTED";

    /** System property that adds names (comma-separated) to {@link #DEFAULT_KEYS}. */
    static final String KEYS_PROPERTY = "humboldt.http.redacted-query-keys";

    /** The names, in lower case, whose value is redacted. */
    static final Set<String> DEFAULT_KEYS = Set.of(
            "awsaccesskeyid", "signature", "sig", "x-goog-signature", "x-amz-signature", "x-amz-credential",
            "x-amz-security-token", "token", "access_token", "id_token", "refresh_token", "auth_token",
            "code", "api_key", "apikey", "api-key", "key_id", "password", "passwd", "pwd", "secret", "client_secret",
            "authorization", "auth", "session", "sessionid", "sid");

    /** The last configured list read, with the names it gave, so that the property is parsed once per value. */
    private record Configured(String raw, Set<String> keys) {
    }

    private static final AtomicReference<Configured> CONFIGURED = new AtomicReference<>(new Configured(null, DEFAULT_KEYS));

    private UrlRedaction() {
    }

    /** The raw query with the value of each credential parameter replaced; {@code null} stays {@code null}. */
    static String query(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return rawQuery;
        Set<String> keys = keys();
        StringBuilder out = new StringBuilder(rawQuery.length());
        int start = 0;
        while (start <= rawQuery.length()) {
            int end = rawQuery.indexOf('&', start);
            if (end < 0) end = rawQuery.length();
            appendParameter(out, rawQuery, start, end, keys);
            if (end < rawQuery.length()) out.append('&');
            start = end + 1;
        }
        return out.toString();
    }

    private static void appendParameter(StringBuilder out, String query, int start, int end, Set<String> keys) {
        int equals = query.indexOf('=', start);
        if (equals < 0 || equals >= end) {
            out.append(query, start, end); // no value: nothing to hide
            return;
        }
        String name = query.substring(start, equals);
        out.append(name).append('=');
        if (keys.contains(decode(name).toLowerCase(Locale.ROOT))) {
            out.append(REDACTED);
        } else {
            out.append(query, equals + 1, end);
        }
    }

    private static String decode(String name) {
        try {
            return URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            return name; // a bad escape is no known name
        }
    }

    /**
     * The URL of an outgoing call without its user information and fragment, and with its query redacted. The
     * authority is cut at its last {@code @} whether or not {@link URI} parsed it as server-based: for a host name
     * such as {@code my_service} it keeps the user information in a registry-based authority that
     * {@link URI#getUserInfo()} does not show.
     */
    static String url(URI uri) {
        if (uri.isOpaque()) return uri.toString();
        StringBuilder out = new StringBuilder();
        if (uri.getScheme() != null) out.append(uri.getScheme()).append(':');
        String authority = uri.getRawAuthority();
        if (authority != null) {
            out.append("//").append(authority.substring(authority.lastIndexOf('@') + 1));
        }
        if (uri.getRawPath() != null) out.append(uri.getRawPath());
        if (uri.getRawQuery() != null) out.append('?').append(query(uri.getRawQuery()));
        return out.toString();
    }

    private static Set<String> keys() {
        String raw = System.getProperty(KEYS_PROPERTY);
        Configured current = CONFIGURED.get();
        if (raw == null) return DEFAULT_KEYS;
        if (raw.equals(current.raw())) return current.keys();
        Set<String> keys = new HashSet<>(DEFAULT_KEYS);
        for (String name : raw.split(",")) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) keys.add(trimmed.toLowerCase(Locale.ROOT));
        }
        Configured next = new Configured(raw, Set.copyOf(keys));
        CONFIGURED.set(next);
        return next.keys();
    }
}
