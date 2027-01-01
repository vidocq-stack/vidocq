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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;


/**
 * Routeur Cassini : sélection best-match JAX-RS 4.0 §3.7.2.
 *
 * <p>Au constructeur, les routes sont triées par spécificité décroissante :</p>
 * <ol>
 *   <li>nombre de caractères littéraux (descendant)</li>
 *   <li>nombre total de groupes capturants (descendant)</li>
 *   <li>nombre de groupes à regex par défaut (descendant)</li>
 * </ol>
 *
 * <p>During routing, this sorted list is traversed and the first
 * template that matches (and whose HTTP verb corresponds) is selected.</p>
 */
public record UriRouter(List<ResourceMethod> routes) {

    // §3.7.2 : first the specificity of the root @Path (class), then the
    // combined template. A sub-resource @Path("resource/subresource")
    // must beat a method @Path("subresource") on @Path("resource").
    // In case of tie, direct routes (non-resolved) take precedence over
    // routes from a sub-resource locator (§3.7.2 Step 2c > Step 2d).
    private static final Comparator<ResourceMethod> BY_SPECIFICITY =
            Comparator.comparingInt(ResourceMethod::classPathLiterals).reversed()
                    .thenComparing(Comparator.comparingInt((ResourceMethod r) -> r.template().literalChars()).reversed())
                    .thenComparing(Comparator.comparingInt((ResourceMethod r) -> r.template().totalCaptures()).reversed())
                    .thenComparing(Comparator.comparingInt(r -> r.template().defaultCaptures()))
                    .thenComparingInt(r -> r.isLocated() ? 1 : 0); // direct routes before located ones

    /** Keeps an immutable copy of {@code routes}, sorted by decreasing specificity. */
    public UriRouter {
        List<ResourceMethod> sorted = new ArrayList<>(routes);
        sorted.sort(BY_SPECIFICITY);
        routes = List.copyOf(sorted);
    }

    public Optional<MatchResult> match(String httpMethod, String path) {
        var all = matchAll(httpMethod, path);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    /** Returns all ResourceMethod instances matching (verb, path).
     *  The Invoker uses this list to filter by @Consumes (request Content-Type)
     *  and @Produces (Accept header) §3.7.2. The method is compared exactly (RFC 9110 §9.1: case-sensitive):
     *  {@code delete} is no {@code DELETE}, which a container's security constraint or a filter would let through
     *  as another method (vidocq-security-scans#125). */
    public List<MatchResult> matchAll(String httpMethod, String path) {
        String normalized = normalize(path);
        String p = stripMatrixParams(normalized); // path without matrix params for matching
        // rawParams: values with matrix params, for PathSegment injection §3.2 — a second match
        // of the winner, only when the path carries any.
        boolean matrix = normalized.indexOf(';') >= 0;
        List<MatchResult> out = new ArrayList<>(2);
        for (ResourceMethod r : routes) {
            // The verb first: the template regex of a route for another verb never runs.
            if (r.httpMethod().equals("*") || r.httpMethod().equals(httpMethod)) {
                addIfMatches(out, r, p, normalized, matrix);
            }
        }
        // §3.3.5: HEAD → GET fallback (body discard on Bridge side)
        if (out.isEmpty() && "HEAD".equals(httpMethod)) {
            for (ResourceMethod r : routes) {
                if ("GET".equals(r.httpMethod())) addIfMatches(out, r, p, normalized, matrix);
            }
        }
        return out;
    }

    /** Adds {@code r} to {@code out} when its template matches {@code p}. */
    private static void addIfMatches(List<MatchResult> out, ResourceMethod r, String p, String normalized,
                                     boolean matrix) {
        Optional<java.util.Map<String, java.util.List<String>>> params = r.template().match(p);
        if (params.isPresent()) {
            out.add(new MatchResult(r, params.get(), rawParams(r, normalized, params.get(), matrix)));
        }
    }

    private static java.util.Map<String, java.util.List<String>> rawParams(
            ResourceMethod r, String normalized, java.util.Map<String, java.util.List<String>> params, boolean matrix) {
        if (!matrix) return params;
        return r.template().match(normalized).orElse(params);
    }

    /** §3.7 : les matrix params (segments contenant ';') ne participent pas
     *  au matching URI → on les strippe avant d'essayer les templates. */
    static String stripMatrixParams(String path) {
        if (path == null || path.indexOf(';') < 0) return path;
        StringBuilder sb = new StringBuilder(path.length());
        int start = 0;
        while (start < path.length()) {
            int slash = path.indexOf('/', start);
            int end = slash < 0 ? path.length() : slash;
            int semi = path.indexOf(';', start);
            int stop = (semi >= 0 && semi < end) ? semi : end;
            sb.append(path, start, stop);
            start = end;
            if (slash >= 0) { sb.append('/'); start = slash + 1; }
        }
        return sb.toString();
    }

    public List<String> methodsAllowedFor(String path) {
        String p = stripMatrixParams(normalize(path));
        List<String> verbs = new ArrayList<>();
        for (ResourceMethod r : routes) {
            if (r.template().match(p).isPresent() && !verbs.contains(r.httpMethod())) {
                verbs.add(r.httpMethod());
            }
        }
        return verbs;
    }

    private static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) return "/";
        String s = canonicalEscapes(raw.startsWith("/") ? raw : "/" + raw);
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * RFC 3986 §2.3, §6.2.2.2: an escape of an unreserved character (letter, digit, {@code -._~}) is the character, and
     * the hex digits of every other escape are upper case. The templates match the path in that one form, whatever
     * the client or a proxy in front wrote.
     */
    private static String canonicalEscapes(String path) {
        if (path.indexOf('%') < 0) return path;
        StringBuilder out = new StringBuilder(path.length());
        int i = 0;
        while (i < path.length()) {
            int hex = escapeAt(path, i);
            if (hex < 0) {
                out.append(path.charAt(i));
                i++;
            } else {
                appendEscape(out, path, i, hex);
                i += 3;
            }
        }
        return out.toString();
    }

    /** The value of the escape {@code %XX} that starts at {@code at}, or -1 when none does. */
    private static int escapeAt(String path, int at) {
        if (path.charAt(at) != '%' || at + 2 >= path.length()) return -1;
        int hi = Character.digit(path.charAt(at + 1), 16);
        int lo = Character.digit(path.charAt(at + 2), 16);
        return hi < 0 || lo < 0 ? -1 : hi * 16 + lo;
    }

    /** The escape of {@code path} at {@code at}, as the character when it is unreserved, else in upper case. */
    private static void appendEscape(StringBuilder out, String path, int at, int value) {
        boolean unreserved = value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z'
                || value >= '0' && value <= '9' || value == '-' || value == '.' || value == '_' || value == '~';
        if (unreserved) {
            out.append((char) value);
        } else {
            out.append('%').append(Character.toUpperCase(path.charAt(at + 1)))
                    .append(Character.toUpperCase(path.charAt(at + 2)));
        }
    }
}
