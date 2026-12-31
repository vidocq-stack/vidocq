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
package io.vidocq.jakartaee.foy.internal.http;

import jakarta.servlet.http.Cookie;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Encoding/decoding of HTTP cookies (RFC 6265).
 * <p>
 * Decoding: parses a {@code Cookie} header entering a list of {@link Cookie}.
 * Encoding: serializes a {@link Cookie} into a full {@code Set-Cookie} line
 * with its attributes (Path, Domain, Max-Age, Secure, HttpOnly, SameSite).
 * </p>
 */
public final class CookieCodec {

    private CookieCodec() {}

    /**
     * Parses every {@code Cookie} field of a request, in order. An HTTP/2 client may split the
     * cookies into several fields (RFC 9113 section 8.2.3), which count as one joined with
     * {@code "; "}.
     */
    public static List<Cookie> parseCookieFields(Iterable<String> fields) {
        List<Cookie> out = new ArrayList<>();
        for (String field : fields) out.addAll(parseCookieHeader(field));
        return out;
    }

    /** Parse the header {@code Cookie}: {@code name1=v1; name2=v2}. */
    public static List<Cookie> parseCookieHeader(String value) {
        List<Cookie> out = new ArrayList<>();
        if (value == null || value.isEmpty()) return out;
        for (String pair : value.split(";", -1)) {
            String trimmed = pair.trim();
            int eq = trimmed.indexOf('=');
            String name = eq < 0 ? "" : trimmed.substring(0, eq).trim();
            String val = trimmed.substring(eq + 1).trim();
            // RFC 6265 §5.4: a client Cookie header holds bare cookies only
            // (name=value). Some clients (or the TCK) may still slip in
            // cookie-attributes (Domain, Path, Expires, Max-Age, ...) copied from
            // a previous Set-Cookie — they are ignored so as not to expose them as
            // "real" cookies.
            // A pair without '=' or without a name is not a cookie either.
            if (name.isEmpty() || isReservedAttribute(name)) continue;
            // RFC 6265: the value may be enclosed in double quotes; they are kept
            // (behaviour expected by TCK CookieTests.getValueQuotedTest — the value
            // must not be unquoted when the server reads it).
            try {
                out.add(new Cookie(name, val));
            } catch (IllegalArgumentException _) {
                // Name/value not compliant with the Cookie rules — skipped silently.
            }
        }
        return out;
    }

    private static boolean isReservedAttribute(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.equals("domain") || n.equals("path") || n.equals("expires")
                || n.equals("max-age") || n.equals("secure") || n.equals("httponly")
                || n.equals("samesite") || n.equals("partitioned") || n.equals("comment")
                || n.startsWith("$");
    }

    /** Serializes a complete {@link Cookie} into line {@code Set-Cookie}. */
    public static String serializeSetCookie(Cookie c) {
        return serializeSetCookie(c, java.time.Clock.systemUTC());
    }

    /**
     * Rejects, with an {@link IllegalArgumentException}, a cookie whose name, value, path, domain
     * or attributes hold CR, LF, NUL or a character above U+00FF: serialised into a
     * {@code Set-Cookie} header, such a character could split the header block (the HTTP/1.1
     * writer emits one byte per char). A {@code ';'} is refused too: it separates the attributes
     * of the line (RFC 6265 section 4.1.1), so a value such as {@code dark; Domain=example.com}
     * would add attributes the application never set. The other characters RFC 6265 leaves out of
     * a cookie value (space, {@code ','}, {@code '"'}, {@code '\'}) are emitted as given.
     */
    public static void checkSerializable(Cookie c) {
        checkAttributeValue("cookie name", c.getName());
        checkAttributeValue("cookie value", c.getValue());
        checkAttributeValue("cookie path", c.getPath());
        checkAttributeValue("cookie domain", c.getDomain());
        for (var e : c.getAttributes().entrySet()) {
            checkAttributeValue("cookie attribute", e.getKey());
            checkAttributeValue("cookie attribute", e.getValue());
        }
    }

    /**
     * The rule of {@link #checkSerializable} for one part of a {@code Set-Cookie} line: the response
     * header rule (CHAPPE-008), and no {@code ';'}. The message never echoes the text.
     */
    public static void checkAttributeValue(String what, String text) {
        HeaderSyntax.checkValue(what, text);
        if (text == null) return;
        int i = text.indexOf(';');
        if (i >= 0) {
            throw new IllegalArgumentException("illegal character ';' at index " + i + " in the " + what
                    + ": it would start a new Set-Cookie attribute");
        }
    }

    /** The longest part of a refused name a message quotes. */
    private static final int QUOTED_NAME_LENGTH = 64;

    /**
     * Returns {@code name} when a {@link Cookie} can carry it as its name, the rule the cookie's constructor applies
     * when a response creates it: not empty, no control character, space, separator ({@code ;}, {@code ,},
     * {@code =}, ...) nor non-ASCII character. Otherwise throws an {@link IllegalArgumentException} naming
     * {@code what} and quoting the name escaped and cut to a bounded length.
     */
    public static String checkCookieName(String what, String name) {
        try {
            return probe(name).getName();
        } catch (IllegalArgumentException _) {
            throw invalidName(what, name);
        }
    }

    /**
     * A cookie named {@code name}, built only to apply the rules of {@link Cookie} and never sent. It is marked
     * {@code Secure} and {@code HttpOnly}, which change none of those rules.
     */
    private static Cookie probe(String name) {
        Cookie probe = new Cookie(name, "");
        probe.setSecure(true);
        probe.setHttpOnly(true);
        return probe;
    }

    /**
     * Refuses, like {@link #checkCookieName}, an attribute name a {@link Cookie} cannot carry: the rule of
     * {@link Cookie#setAttribute}, which is the cookie-name rule.
     */
    public static void checkAttributeName(String what, String name) {
        try {
            probe("n").setAttribute(name, null);
        } catch (IllegalArgumentException _) {
            throw invalidName(what, name);
        }
    }

    private static IllegalArgumentException invalidName(String what, String name) {
        return new IllegalArgumentException("invalid " + what + " " + quoted(name)
                + ": a cookie name is a non-empty token, without control characters, spaces, separators"
                + " such as ';', ',' or '=', or non-ASCII characters");
    }

    /**
     * {@code text} in double quotes, every character outside printable ASCII, a backslash and a double quote as a
     * Unicode escape, cut short.
     */
    private static String quoted(String text) {
        if (text == null) return "null";
        var out = new StringBuilder("\"");
        int end = Math.min(text.length(), QUOTED_NAME_LENGTH);
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            if (isQuotedAsIs(c)) out.append(c);
            else out.append(String.format("\\u%04x", (int) c));
        }
        out.append('"');
        if (text.length() > end) out.append(" (").append(text.length()).append(" characters)");
        return out.toString();
    }

    private static boolean isQuotedAsIs(char c) {
        return c >= 0x20 && c <= 0x7e && c != '\\' && c != '"';
    }

    /** RFC 7231 §7.1.1.1 IMF-fixdate, e.g. {@code Sun, 06 Nov 1994 08:49:37 GMT}. */
    public static String formatImfFixdate(java.time.Instant instant) {
        return IMF_FIXDATE.format(instant);
    }

    private static final java.time.format.DateTimeFormatter IMF_FIXDATE =
            java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
                    .withZone(java.time.ZoneOffset.UTC);

    /** Package-private seam: the clock drives {@code Expires} so tests can pin it. */
    static String serializeSetCookie(Cookie c, java.time.Clock clock) {
        checkSerializable(c);
        StringBuilder sb = new StringBuilder();
        sb.append(c.getName()).append('=').append(c.getValue() == null ? "" : c.getValue());
        if (c.getPath() != null) sb.append("; Path=").append(c.getPath());
        if (c.getDomain() != null) sb.append("; Domain=").append(c.getDomain());
        appendExpiry(sb, c.getMaxAge(), clock);
        if (c.getSecure()) sb.append("; Secure");
        if (c.isHttpOnly()) sb.append("; HttpOnly");
        String sameSite = c.getAttribute("SameSite");
        if (sameSite != null) sb.append("; SameSite=").append(sameSite);
        // Servlet 6.1 section 7.1: the "Partitioned" attribute (Chrome partitioning) is emitted as a flag.
        String partitioned = c.getAttribute("Partitioned");
        // The flag is on when the attribute is set (non-null value), even empty.
        if (partitioned != null && (partitioned.isEmpty() || "true".equalsIgnoreCase(partitioned))) {
            sb.append("; Partitioned");
        }
        appendCustomAttributes(sb, c);
        return sb.toString();
    }

    /** The attributes {@link #appendCustomAttributes} leaves out: emitted by name, or never. */
    private static final Set<String> STANDARD_ATTRIBUTES = Set.of(
            "samesite", "partitioned", "path", "domain", "max-age", "secure", "httponly", "comment");

    private static void appendExpiry(StringBuilder sb, int age, java.time.Clock clock) {
        if (age == 0) {
            // RFC 6265: Max-Age=0 expires the cookie immediately; Expires in the past
            // keeps clients that ignore Max-Age working. The TCK requires
            // that no Max-Age attribute accompanies it.
            sb.append("; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
        } else if (age > 0) {
            sb.append("; Expires=").append(formatImfFixdate(clock.instant().plusSeconds(age)));
            sb.append("; Max-Age=").append(age);
        }
    }

    /** The other attributes given to {@code setAttribute}, as they are ({@code name=value}, or a bare name). */
    private static void appendCustomAttributes(StringBuilder sb, Cookie c) {
        for (var e : c.getAttributes().entrySet()) {
            String k = e.getKey();
            if (k != null && !STANDARD_ATTRIBUTES.contains(k.toLowerCase(java.util.Locale.ROOT))) {
                sb.append("; ").append(k);
                if (e.getValue() != null && !e.getValue().isEmpty()) sb.append('=').append(e.getValue());
            }
        }
    }
}
