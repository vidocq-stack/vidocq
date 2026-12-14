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
package io.vidocq.cassini.internal;

import jakarta.ws.rs.WebApplicationException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code application/x-www-form-urlencoded} decoder (RFC 3986).
 *
 * <p>Lazily reads the HTTP body, parsing it into {@code Map<name, List<value>>}.
 * Values are decoded as UTF-8 after replacing {@code '+'} → {@code ' '}
 * as required by the historical MIME type.</p>
 *
 * <p>A form body holds at most {@value #DEFAULT_MAX_FIELDS} fields, non-empty pairs counted as sent, repeated names
 * included; one more is a 413, as for the parts of a multipart body, and the system property {@value #MAX_FIELDS}
 * changes the bound. A 10 MiB body of distinct names kept about 30 times its size as map entries and lists
 * (vidocq-security-scans#133, scan finding {@code 20261203-F27}). A query string is not counted: the request target
 * bounds it.</p>
 */
public final class FormDecoder {

    /** The system property that bounds the fields of a form body. */
    static final String MAX_FIELDS = "io.vidocq.cassini.form.maxFields";
    /** Default of {@link #MAX_FIELDS}. */
    static final int DEFAULT_MAX_FIELDS = 1_000;
    /** RFC 9110 §15.5.14 Content Too Large. */
    private static final int CONTENT_TOO_LARGE = 413;

    private FormDecoder() {}

    /** A form body, decoded, with at most {@link #MAX_FIELDS} fields. */
    public static Map<String, List<String>> decode(byte[] body) {
        return parseBody(new String(body, StandardCharsets.UTF_8), true);
    }

    public static Map<String, List<String>> decode(InputStream in) throws IOException {
        return decode(in.readAllBytes());
    }

    public static Map<String, List<String>> parse(String body) {
        return parse(body, true);
    }

    /** A query string, with no bound on its fields. If {@code decode} is {@code false}, preserves raw {@code %XX}
     *  triplets and does not turn {@code '+'} into a space — used for
     *  {@code @Encoded} §3.2. */
    public static Map<String, List<String>> parse(String body, boolean decode) {
        return parse(body, decode, Integer.MAX_VALUE);
    }

    /** A form body, as {@link #parse(String, boolean)} reads it, with at most {@link #MAX_FIELDS} fields. */
    public static Map<String, List<String>> parseBody(String body, boolean decode) {
        return parse(body, decode, maxFields());
    }

    /** One pass over {@code body}: a pair at a time, counted before it is kept. */
    private static Map<String, List<String>> parse(String body, boolean decode, int maxFields) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) return out;
        int fields = 0;
        int from = 0;
        int length = body.length();
        while (from <= length) {
            int end = body.indexOf('&', from);
            if (end < 0) end = length;
            if (end > from) {
                if (++fields > maxFields) {
                    throw new WebApplicationException("application/x-www-form-urlencoded body with more than "
                            + maxFields + " fields (system property " + MAX_FIELDS + ")", CONTENT_TOO_LARGE);
                }
                addPair(out, body.substring(from, end), decode);
            }
            from = end + 1;
        }
        return out;
    }

    /** The positive integer of {@link #MAX_FIELDS}, read when a body is read, or its default. */
    private static int maxFields() {
        Integer configured = Integer.getInteger(MAX_FIELDS);
        return configured == null || configured <= 0 ? DEFAULT_MAX_FIELDS : configured;
    }

    /** Adds one {@code name[=value]} pair; a pair without {@code '='} has an empty value. */
    private static void addPair(Map<String, List<String>> out, String pair, boolean decode) {
        int eq = pair.indexOf('=');
        String name;
        String value;
        if (eq < 0) {
            name = decode ? decodeToken(pair) : pair;
            value = "";
        } else {
            String rawName = pair.substring(0, eq);
            String rawValue = pair.substring(eq + 1);
            name = decode ? decodeToken(rawName) : rawName;
            value = decode ? decodeToken(rawValue) : rawValue;
        }
        out.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    }

    private static String decodeToken(String raw) {
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }
}
