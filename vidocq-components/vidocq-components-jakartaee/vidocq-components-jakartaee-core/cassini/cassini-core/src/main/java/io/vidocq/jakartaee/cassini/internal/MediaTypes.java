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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.core.MediaType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Helpers pour {@link MediaType} : parsing, matching par wildcard, tri par
 * qualité et sélection best-match (§3.8 Content Negotiation).
 */
public final class MediaTypes {

    public static final MediaType WILDCARD = MediaType.WILDCARD_TYPE;

    /**
     * Parsed media types by their raw string, parsed lists by their raw header, and the lists
     * declared by {@code @Produces} / {@code @Consumes} by their declared strings. The few strings
     * of a deployment come back on every request, and a parsed {@link MediaType} is immutable
     * (its parameter map is unmodifiable), so it can be shared. Bounded: at the bound the cache is
     * emptied and starts over, so that a client flooding new headers neither grows it nor keeps
     * the deployment's own strings out of it. Bounded in size too: a value longer than
     * {@link #MAX_CACHED_LENGTH} is parsed each time it comes and kept by no cache, nor are the media types of such an
     * {@code Accept}; 1024 entries of an 8 KiB header each kept about 736 MB (vidocq-security-scans#134).
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, MediaType> PARSED =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, List<MediaType>> PARSED_LISTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<List<String>, List<MediaType>> DECLARED =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_CACHED = 1024;
    /**
     * The longest raw value a cache keeps: the values of a deployment and of real clients are shorter (a browser's
     * {@code Accept} has about 135 characters).
     */
    static final int MAX_CACHED_LENGTH = 256;

    private MediaTypes() {}

    /** Parse "type/subtype;p1=v1;q=0.8" en {@link MediaType}. Défaut wildcard. */
    public static MediaType parse(String raw) {
        if (raw == null || raw.isBlank()) return WILDCARD;
        if (raw.length() > MAX_CACHED_LENGTH) return parseUncached(raw);
        MediaType cached = PARSED.get(raw);
        if (cached != null) return cached;
        return remember(PARSED, raw, parseUncached(raw));
    }

    /** The number of parsed media types kept, for the tests of the bound. */
    public static int cachedParses() {
        return PARSED.size();
    }

    private static <K, V> V remember(java.util.concurrent.ConcurrentHashMap<K, V> cache, K key, V value) {
        if (cache.size() >= MAX_CACHED) cache.clear();
        V first = cache.putIfAbsent(key, value);
        return first != null ? first : value;
    }

    private static MediaType parseUncached(String raw) {
        List<String> parts = splitOutsideQuotes(raw, ';');
        String[] ts = parts.get(0).trim().split("/", 2);
        if (ts.length < 2) {
            throw new IllegalArgumentException("Invalid media type: " + RequestText.excerpt(raw));
        }
        String type = ts[0].trim().isEmpty() ? "*" : ts[0].trim();
        String subtype = ts[1].trim().isEmpty() ? "*" : ts[1].trim();
        // RFC 7231 token : lettres, chiffres, et quelques symboles. On rejette
        // clearly invalid characters (backslash, espace, etc.).
        if (!isValidMediaTypeToken(type) || !isValidMediaTypeToken(subtype)) {
            throw new IllegalArgumentException("Invalid media type: " + RequestText.excerpt(raw));
        }
        Map<String, String> params = new HashMap<>();
        for (int i = 1; i < parts.size(); i++) {
            String seg = parts.get(i).trim();
            if (seg.isEmpty()) continue;
            int eq = seg.indexOf('=');
            if (eq < 0) {
                params.put(seg, "");
            } else {
                params.put(seg.substring(0, eq).trim(), parameterValue(seg.substring(eq + 1).trim(), raw));
            }
        }
        return new MediaType(type, subtype, params);
    }

    /**
     * RFC 9110 §5.6.6: a parameter value is a token or a quoted-string. A quoted one is read whole, its escapes
     * resolved; an unquoted one that holds a comma, a space, a quote or a control character is no token, and a peer
     * that reads the header differently would see a second media type in it.
     */
    private static String parameterValue(String value, String raw) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return unquote(value, raw);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ',' || c == ' ' || c == '"' || c <= 31 || c == 127) {
                throw new IllegalArgumentException("Invalid media type: " + RequestText.excerpt(raw));
            }
        }
        return value;
    }

    /** Splits at {@code separator}, except inside a quoted-string (RFC 9110 §5.6.4), where {@code \} escapes. */
    private static List<String> splitOutsideQuotes(String raw, char separator) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (quoted && c == '\\' && i + 1 < raw.length()) {
                current.append(c).append(raw.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '"') quoted = !quoted;
            if (c == separator && !quoted) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
            i++;
        }
        parts.add(current.toString());
        return parts;
    }

    private static boolean isValidMediaTypeToken(String s) {
        if (s == null || s.isEmpty()) return false;
        if ("*".equals(s)) return true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"' || c == ',' || c == ';' || c == '=' || c == ' '
                    || c == '<' || c == '>' || c == '(' || c == ')' || c == '[' || c == ']'
                    || c <= 31 || c >= 127) return false;
        }
        return true;
    }

    /** Parses a comma-separated header ({@code Accept}) into a read-only list. */
    public static List<MediaType> parseList(String raw) {
        if (raw == null || raw.isBlank()) return List.of(WILDCARD);
        boolean cacheable = raw.length() <= MAX_CACHED_LENGTH;
        if (cacheable) {
            List<MediaType> cached = PARSED_LISTS.get(raw);
            if (cached != null) return cached;
        }
        List<MediaType> out = new ArrayList<>();
        for (String tok : splitOutsideQuotes(raw, ',')) {
            if (!tok.isBlank()) out.add(cacheable ? parse(tok) : parseUncached(tok));
        }
        List<MediaType> parsed = List.copyOf(out);
        return cacheable ? remember(PARSED_LISTS, raw, parsed) : parsed;
    }

    /** True if {@code a} and {@code b} are compatible (wildcard included). */
    public static boolean matches(MediaType a, MediaType b) {
        if (a == null || b == null) return false;
        if (!a.isWildcardType() && !b.isWildcardType() && !a.getType().equalsIgnoreCase(b.getType())) return false;
        return a.isWildcardSubtype() || b.isWildcardSubtype()
                || a.getSubtype().equalsIgnoreCase(b.getSubtype());
    }

    /** Takes client Accept + @Produces method, returns the best match (most specific). */
    public static Optional<MediaType> pickProduced(List<MediaType> accepts,
                                                   List<MediaType> produces) {
        boolean producesExplicit = !produces.isEmpty();
        if (produces.isEmpty()) produces = List.of(WILDCARD);
        List<MediaType> effectiveAccepts = accepts.isEmpty() ? List.of(WILDCARD) : accepts;
        List<MediaType> sortedAccepts = new ArrayList<>(effectiveAccepts);
        sortedAccepts.sort(Comparator.comparingDouble(MediaTypes::quality).reversed());
        for (MediaType a : sortedAccepts) {
            MediaType best = bestProducedFor(a, produces);
            if (best != null && !(producesExplicit && best.isWildcardSubtype())) return Optional.of(best);
        }
        return Optional.empty();
    }

    /** The {@code produces} entry compatible with {@code accept} that has the highest qs, then the
     *  highest specificity (a wildcard {@code produces} entry yields {@code accept} itself); {@code null}
     *  when none is compatible. */
    private static MediaType bestProducedFor(MediaType accept, List<MediaType> produces) {
        MediaType best = null;
        double bestSourceQ = -1;
        int bestSpec = -1;
        for (MediaType p : produces) {
            if (!matches(accept, p)) continue;
            MediaType candidate = p.isWildcardSubtype() || p.isWildcardType() ? accept : p;
            double sq = sourceQuality(p);
            int spec = specificity(candidate);
            // Prioritize higher qs, then specificity.
            if (sq > bestSourceQ || (sq == bestSourceQ && spec > bestSpec)) {
                best = candidate;
                bestSourceQ = sq;
                bestSpec = spec;
            }
        }
        return best;
    }

    private static double sourceQuality(MediaType mt) {
        return weight(mt.getParameters().get("qs"));
    }

    /** Request Content-Type vs @Consumes method. */
    public static boolean consumesMatches(MediaType contentType, List<MediaType> consumes) {
        if (consumes.isEmpty()) return true;
        for (MediaType c : consumes) if (matches(contentType, c)) return true;
        return false;
    }

    /** The {@code q} weight of {@code mt}, within 0 and 1 (RFC 9110 §12.4.2); 1 when absent or no number. */
    public static double quality(MediaType mt) {
        return weight(mt.getParameters().get("q"));
    }

    /** A weight within 0 and 1: a value past them is clamped, one that is no number (NaN included) is 1. */
    static double weight(String value) {
        if (value == null) return 1.0;
        try {
            double v = Double.parseDouble(value);
            return Double.isNaN(v) ? 1.0 : Math.clamp(v, 0.0, 1.0);
        } catch (NumberFormatException _) {
            return 1.0;
        }
    }

    private static int specificity(MediaType mt) {
        int s = 0;
        if (!mt.isWildcardType()) s += 2;
        if (!mt.isWildcardSubtype()) s += 1;
        return s;
    }

    /** The quoted-string {@code s}, quotes included, without them and with its escapes resolved. */
    private static String unquote(String s, String raw) {
        StringBuilder out = new StringBuilder(s.length());
        int end = s.length() - 1;
        int i = 1;
        while (i < end) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < end) {
                c = s.charAt(i + 1);
                i += 2;
            } else {
                if (c == '"' || c <= 31 && c != '\t' || c == 127) {
                    throw new IllegalArgumentException("Invalid media type: " + RequestText.excerpt(raw));
                }
                i++;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** The media types declared by {@code @Produces} / {@code @Consumes}, as a read-only list in
     *  declaration order. */
    public static List<MediaType> fromSet(java.util.Set<String> raws) {
        if (raws == null || raws.isEmpty()) return List.of();
        // Keyed by the declared strings in their order: equal sets in another order keep their own
        // list, so that the ties of the negotiation break as declared.
        List<String> key = List.copyOf(raws);
        List<MediaType> cached = DECLARED.get(key);
        if (cached != null) return cached;
        List<MediaType> out = new ArrayList<>(raws.size());
        for (String r : key) {
            // Jersey/RestEasy allow @Consumes/@Produces("a,b") — a single
            // String containing multiple media-types separated by comma.
            if (r != null && r.indexOf(',') >= 0 && r.indexOf(';') < 0) {
                for (String tok : r.split(",", -1)) if (!tok.isBlank()) out.add(parse(tok));
            } else {
                out.add(parse(r));
            }
        }
        return remember(DECLARED, key, List.copyOf(out));
    }

    /**
     * Serializes a {@link MediaType} without going through
     * {@link jakarta.ws.rs.ext.RuntimeDelegate} (which Cassini does not
     * provide before M2e).
     */
    public static String format(MediaType mt) {
        if (mt == null) return "*/*";
        if (!isValidMediaTypeToken(mt.getType()) || !isValidMediaTypeToken(mt.getSubtype())) {
            throw new IllegalArgumentException("Invalid media type: " + RequestText.excerpt(mt.getType() + "/" + mt.getSubtype()));
        }
        StringBuilder sb = new StringBuilder();
        sb.append(mt.getType()).append('/').append(mt.getSubtype());
        for (Map.Entry<String, String> e : mt.getParameters().entrySet()) {
            String name = e.getKey();
            if (!isToken(name)) {
                throw new IllegalArgumentException("Invalid media type parameter name: " + RequestText.excerpt(name));
            }
            sb.append(';').append(name).append('=');
            appendValue(sb, e.getValue());
        }
        return sb.toString();
    }

    /** RFC 9110 §5.6.6: the value as a token when it is one, else as a quoted-string with {@code \} and {@code "} escaped. */
    private static void appendValue(StringBuilder sb, String value) {
        String v = value == null ? "" : value;
        if (isToken(v)) {
            sb.append(v);
            return;
        }
        sb.append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c <= 31 && c != '\t' || c == 127) {
                throw new IllegalArgumentException("Invalid media type parameter value: a control character");
            }
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }

    /** RFC 9110 §5.6.2: one or more of the visible ASCII characters other than the delimiters. */
    private static boolean isToken(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!ok) return false;
        }
        return true;
    }
}
