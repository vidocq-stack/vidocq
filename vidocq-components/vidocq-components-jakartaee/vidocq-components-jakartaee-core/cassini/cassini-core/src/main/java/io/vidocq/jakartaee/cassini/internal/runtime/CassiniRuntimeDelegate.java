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
package io.vidocq.jakartaee.cassini.internal.runtime;

import io.vidocq.jakartaee.cassini.internal.MediaTypes;
import io.vidocq.jakartaee.cassini.internal.RequestText;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.Variant;
import jakarta.ws.rs.ext.RuntimeDelegate;

import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;

/**
 * Implémentation minimale de {@link RuntimeDelegate} pour débloquer
 * {@code Response.ok()}, {@code MediaType.toString()} et
 * {@link UriBuilder} côté code utilisateur.
 */
public class CassiniRuntimeDelegate extends RuntimeDelegate {

    @Override public UriBuilder createUriBuilder() { return new CassiniUriBuilder(); }

    // Expose fromResource/fromMethod via UriBuilder.fromResource side (static fallback).
    // UriBuilder.fromResource() calls createUriBuilder().uri(...) internally in spec,
    // but CassiniUriBuilder.fromResource(Class) is our own helper.

    @Override public Response.ResponseBuilder createResponseBuilder() { return new CassiniResponseBuilder(); }

    @Override public Variant.VariantListBuilder createVariantListBuilder() {
        return new StubVariantListBuilder();
    }

    @Override public <T> T createEndpoint(Application application, Class<T> endpointType) {
        if (application == null) throw new IllegalArgumentException("application is null");
        if (endpointType == null) throw new IllegalArgumentException("endpointType is null");
        throw new UnsupportedOperationException("createEndpoint not supported");
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> HeaderDelegate<T> createHeaderDelegate(Class<T> type) {
        if (type == null) throw new IllegalArgumentException("type is null");
        if (type == MediaType.class) return (HeaderDelegate<T>) new MediaTypeDelegate();
        if (type == jakarta.ws.rs.core.NewCookie.class) return (HeaderDelegate<T>) new NewCookieDelegate();
        if (type == jakarta.ws.rs.core.Cookie.class) return (HeaderDelegate<T>) new CookieDelegate();
        if (type == jakarta.ws.rs.core.EntityTag.class) return (HeaderDelegate<T>) new EntityTagDelegate();
        if (type == jakarta.ws.rs.core.CacheControl.class) return (HeaderDelegate<T>) new CacheControlDelegate();
        if (type == jakarta.ws.rs.core.Link.class) return (HeaderDelegate<T>) new LinkDelegate();
        if (type == java.util.Date.class) return (HeaderDelegate<T>) new DateDelegate();
        return (HeaderDelegate<T>) new ToStringDelegate();
    }

    @Override public Link.Builder createLinkBuilder() {
        return new StubLinkBuilder();
    }

    @Override public EntityPart.Builder createEntityPartBuilder(String name) {
        return new io.vidocq.jakartaee.cassini.internal.multipart.CassiniEntityPartBuilder(name);
    }

    @Override public SeBootstrap.Configuration.Builder createConfigurationBuilder() {
        return new CassiniBootstrapConfigBuilder();
    }

    /**
     * Hands the start over to the transport: this delegate has no server. {@code RuntimeDelegate.getInstance()} gives
     * the first delegate found, which may be the one of {@code cassini-client} or {@code cassini-servlet} although a
     * transport is there too (BUG-20261204-41).
     */
    @Override public CompletionStage<SeBootstrap.Instance> bootstrap(Application application, SeBootstrap.Configuration config) {
        return transport()
                .map(transport -> transport.bootstrap(application, config))
                .orElseGet(() -> CompletableFuture.failedFuture(new UnsupportedOperationException("SeBootstrap requires"
                        + " a transport adapter: cassini-chappe or cassini-jdk-http, on the module path or the class path")));
    }

    /** The first transport, looked up as {@code RuntimeDelegate.getInstance()} looks up its delegate. */
    private static Optional<RuntimeDelegate> transport() {
        return Stream.of(Thread.currentThread().getContextClassLoader(), CassiniRuntimeDelegate.class.getClassLoader())
                .distinct()
                .flatMap(loader -> ServiceLoader.load(RuntimeDelegate.class, loader).stream())
                .filter(delegate -> TransportRuntimeDelegate.class.isAssignableFrom(delegate.type()))
                .map(ServiceLoader.Provider::get)
                .findFirst();
    }

    @Override public CompletionStage<SeBootstrap.Instance> bootstrap(Class<? extends Application> clazz, SeBootstrap.Configuration config) {
        try {
            return bootstrap(clazz.getDeclaredConstructor().newInstance(), config);
        } catch (ReflectiveOperationException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static final class CassiniBootstrapConfigBuilder implements SeBootstrap.Configuration.Builder {
        private static final java.util.Map<String, Object> DEFAULTS = java.util.Map.of(
                SeBootstrap.Configuration.PROTOCOL, "HTTP",
                SeBootstrap.Configuration.HOST, "localhost",
                SeBootstrap.Configuration.PORT, SeBootstrap.Configuration.DEFAULT_PORT,
                SeBootstrap.Configuration.ROOT_PATH, "/");

        private final java.util.Map<String, Object> props = new java.util.HashMap<>(DEFAULTS);

        /** A null value is the default one: {@code sslContext(null)} asks for the default context. */
        @Override public SeBootstrap.Configuration.Builder property(String name, Object value) {
            Object effective = value != null ? value : DEFAULTS.get(name);
            if (effective != null) props.put(name, effective);
            else props.remove(name);
            return this;
        }
        @Override public <T> SeBootstrap.Configuration.Builder from(java.util.function.BiFunction<String, Class<T>, java.util.Optional<T>> src) {
             // §3.10 : queries the external function for standard keys.
            tryRead(src, SeBootstrap.Configuration.PROTOCOL, String.class);
            tryRead(src, SeBootstrap.Configuration.HOST, String.class);
            tryRead(src, SeBootstrap.Configuration.PORT, Integer.class);
            tryRead(src, SeBootstrap.Configuration.ROOT_PATH, String.class);
            tryRead(src, SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION,
                    SeBootstrap.Configuration.SSLClientAuthentication.class);
            tryRead(src, SeBootstrap.Configuration.SSL_CONTEXT, javax.net.ssl.SSLContext.class);
            return this;
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        private <T, V> void tryRead(java.util.function.BiFunction<String, Class<T>, java.util.Optional<T>> src,
                                    String key, Class<V> type) {
            try {
                Object raw = ((java.util.function.BiFunction) src).apply(key, type);
                if (raw instanceof java.util.Optional<?> opt) {
                    opt.ifPresent(v -> props.put(key, v));
                }
            } catch (RuntimeException _) {
                // a property the source cannot provide is left unset
            }
        }
        @Override public SeBootstrap.Configuration build() {
            return new CassiniBootstrapConfig(java.util.Map.copyOf(props));
        }
    }

    record CassiniBootstrapConfig(java.util.Map<String, Object> props) implements SeBootstrap.Configuration {
        @Override public Object property(String name) { return props.get(name); }
    }

    private static final class MediaTypeDelegate implements HeaderDelegate<MediaType> {
        @Override public MediaType fromString(String value) {
            if (value == null) throw new IllegalArgumentException("value is null");
            return MediaTypes.parse(value);
        }
        @Override public String toString(MediaType value) {
            if (value == null) throw new IllegalArgumentException("value is null");
            return MediaTypes.format(value);
        }
    }

    private static final class ToStringDelegate implements HeaderDelegate<Object> {
        @Override public Object fromString(String value) {
            if (value == null) throw new IllegalArgumentException("value is null");
            return value;
        }
        @Override public String toString(Object value) {
            if (value == null) throw new IllegalArgumentException("value is null");
            return value.toString();
        }
    }

    private static final class NewCookieDelegate implements HeaderDelegate<jakarta.ws.rs.core.NewCookie> {
        /** The {@code SameSite} attribute as written (RFC 6265bis): {@code Strict}, {@code Lax} or {@code None}. */
        private static String sameSite(jakarta.ws.rs.core.NewCookie.SameSite sameSite) {
            return switch (sameSite) {
                case STRICT -> "Strict";
                case LAX -> "Lax";
                case NONE -> "None";
            };
        }

        /** The {@code SameSite} attribute read, in any case; {@code null} for a value it does not name. */
        private static jakarta.ws.rs.core.NewCookie.SameSite sameSite(String value) {
            for (jakarta.ws.rs.core.NewCookie.SameSite candidate : jakarta.ws.rs.core.NewCookie.SameSite.values()) {
                if (candidate.name().equalsIgnoreCase(value)) return candidate;
            }
            return null;
        }

        @Override public jakarta.ws.rs.core.NewCookie fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            // Parsing basique name=value; attr=val; ...
            String[] parts = s.split(";", -1);
            String name = null;
            String value = null;
            String path = null;
            String domain = null;
            String comment = null;
            int maxAge = -1;
            boolean secure = false;
            boolean httpOnly = false;
            int version = 1;
            java.util.Date expiry = null;
            jakarta.ws.rs.core.NewCookie.SameSite sameSite = null;
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim();
                int eq = p.indexOf('=');
                String k = attributeName(p, eq);
                String v = attributeValue(p, eq);
                if (i == 0) { name = k; value = v; continue; }
                switch (k.toLowerCase(java.util.Locale.ROOT)) {
                    case "path" -> path = v;
                    case "domain" -> domain = v;
                    case "comment" -> comment = v;
                    case "max-age" -> maxAge = parseIntOr(v, maxAge);
                    case "version" -> version = parseIntOr(v, version);
                    case "secure" -> secure = true;
                    case "httponly" -> httpOnly = true;
                    case "expires" -> expiry = new DateDelegate().fromString(v);
                    case "samesite" -> sameSite = sameSite(v);
                    default -> { /* unknown attribute: ignored, like before */ }
                }
            }
            return new jakarta.ws.rs.core.NewCookie.Builder(name).value(value).path(path)
                    .domain(domain).comment(comment).maxAge(maxAge).version(version)
                    .secure(secure).httpOnly(httpOnly).expiry(expiry).sameSite(sameSite).build();
        }
        @Override public String toString(jakarta.ws.rs.core.NewCookie c) {
            if (c == null) throw new IllegalArgumentException("value is null");
            StringBuilder sb = new StringBuilder();
            sb.append(cookieName(c.getName())).append('=').append(cookieText("value", c.getValue()));
            if (c.getVersion() > 0) sb.append(";Version=").append(c.getVersion());
            if (c.getPath() != null) sb.append(";Path=").append(cookieText("Path", c.getPath()));
            if (c.getDomain() != null) sb.append(";Domain=").append(cookieText("Domain", c.getDomain()));
            if (c.getMaxAge() != -1) sb.append(";Max-Age=").append(c.getMaxAge());
            if (c.getComment() != null) sb.append(";Comment=").append(cookieText("Comment", c.getComment()));
            if (c.isSecure()) sb.append(";Secure");
            if (c.isHttpOnly()) sb.append(";HttpOnly");
            if (c.getExpiry() != null) sb.append(";Expires=").append(new DateDelegate().toString(c.getExpiry()));
            if (c.getSameSite() != null) sb.append(";SameSite=").append(sameSite(c.getSameSite()));
            return sb.toString();
        }
    }

    private static final class CookieDelegate implements HeaderDelegate<jakarta.ws.rs.core.Cookie> {
        @Override public jakarta.ws.rs.core.Cookie fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            // Parsing RFC 2965 / 6265 : $Version=1; NAME=VALUE; $Path="/"; $Domain=".."
            // §4.3 : preserves the case of name and value (the test
            // checkCreatedHeaderDelegateCookieTest does a round-trip).
            String name = null;
            String value = null;
            String path = null;
            String domain = null;
            int version = 0;
            for (String pair : s.split(";", -1)) {
                String p = pair.trim();
                if (p.isEmpty()) continue;
                int eq = p.indexOf('=');
                String k = attributeName(p, eq);
                String v = attributeValue(p, eq);
                if ("$Version".equalsIgnoreCase(k)) {
                    version = parseIntOr(v, version);
                } else if ("$Path".equalsIgnoreCase(k)) {
                    path = v;
                } else if ("$Domain".equalsIgnoreCase(k)) {
                    domain = v;
                } else if (name == null) {
                    name = k;
                    value = v;
                }
            }
            if (name == null) name = s.trim();
            jakarta.ws.rs.core.Cookie.Builder b = new jakarta.ws.rs.core.Cookie.Builder(name)
                    .value(value).version(version);
            if (path != null) b.path(path);
            if (domain != null) b.domain(domain);
            return b.build();
        }
        @Override public String toString(jakarta.ws.rs.core.Cookie c) {
            if (c == null) throw new IllegalArgumentException("value is null");
            StringBuilder sb = new StringBuilder();
            if (c.getVersion() > 0) sb.append("$Version=").append(c.getVersion()).append(";");
            sb.append(cookieName(c.getName())).append('=').append(cookieText("value", c.getValue()));
            if (c.getPath() != null) sb.append(";$Path=").append(cookieText("Path", c.getPath()));
            if (c.getDomain() != null) sb.append(";$Domain=").append(cookieText("Domain", c.getDomain()));
            return sb.toString();
        }
    }

    private static final class EntityTagDelegate implements HeaderDelegate<jakarta.ws.rs.core.EntityTag> {
        @Override public jakarta.ws.rs.core.EntityTag fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            boolean weak = s.startsWith("W/");
            String tag = weak ? s.substring(2) : s;
            tag = stripQuotes(tag.trim());
            return new jakarta.ws.rs.core.EntityTag(tag, weak);
        }
        @Override public String toString(jakarta.ws.rs.core.EntityTag e) {
            if (e == null) throw new IllegalArgumentException("value is null");
            return (e.isWeak() ? "W/" : "") + "\"" + e.getValue() + "\"";
        }
    }

    private static final class CacheControlDelegate implements HeaderDelegate<jakarta.ws.rs.core.CacheControl> {
        @Override public jakarta.ws.rs.core.CacheControl fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            jakarta.ws.rs.core.CacheControl cc = new jakarta.ws.rs.core.CacheControl();
            cc.setNoTransform(false);
            for (String tok : splitDirectives(s)) {
                String t = tok.trim();
                if (t.isEmpty()) continue;
                int eq = t.indexOf('=');
                String name = attributeName(t, eq);
                String value = attributeValue(t, eq);
                switch (name.toLowerCase(java.util.Locale.ROOT)) {
                    case "no-cache" -> {
                        cc.setNoCache(true);
                        addFields(cc.getNoCacheFields(), value);
                    }
                    case "no-store" -> cc.setNoStore(true);
                    case "no-transform" -> cc.setNoTransform(true);
                    case "private" -> {
                        cc.setPrivate(true);
                        addFields(cc.getPrivateFields(), value);
                    }
                    case "must-revalidate" -> cc.setMustRevalidate(true);
                    case "proxy-revalidate" -> cc.setProxyRevalidate(true);
                    case "max-age" -> cc.setMaxAge(parseIntOr(value, cc.getMaxAge()));
                    case "s-maxage" -> cc.setSMaxAge(parseIntOr(value, cc.getSMaxAge()));
                    // "public" and any unknown directive land in the extension map so
                    // they survive a round-trip (CacheControl does not model them).
                    default -> cc.getCacheExtension().put(name, value);
                }
            }
            return cc;
        }

        /** Splits on commas that are OUTSIDE double quotes (RFC 7234 §5.2:
         *  private/no-cache take a quoted comma-separated field list). */
        private static java.util.List<String> splitDirectives(String s) {
            java.util.List<String> out = new java.util.ArrayList<>();
            int start = 0;
            boolean inQuotes = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"') inQuotes = !inQuotes;
                else if (c == ',' && !inQuotes) { out.add(s.substring(start, i)); start = i + 1; }
            }
            out.add(s.substring(start));
            return out;
        }

        /** A quoted field list ("a,b") expands to its individual field names. */
        private static void addFields(java.util.List<String> target, String value) {
            if (value.isEmpty()) return;
            for (String f : value.split(",", -1)) {
                String trimmed = stripQuotes(f.trim());
                if (!trimmed.isEmpty()) target.add(trimmed);
            }
        }
        @Override public String toString(jakarta.ws.rs.core.CacheControl c) {
            if (c == null) throw new IllegalArgumentException("value is null");
            StringBuilder sb = new StringBuilder();
            if (c.isPrivate()) appendWithFields(sb, "private", c.getPrivateFields());
            if (c.isNoCache()) appendWithFields(sb, "no-cache", c.getNoCacheFields());
            if (c.isNoStore()) append(sb, "no-store");
            if (c.isNoTransform()) append(sb, "no-transform");
            if (c.isMustRevalidate()) append(sb, "must-revalidate");
            if (c.isProxyRevalidate()) append(sb, "proxy-revalidate");
            if (c.getMaxAge() != -1) append(sb, "max-age=" + c.getMaxAge());
            if (c.getSMaxAge() != -1) append(sb, "s-maxage=" + c.getSMaxAge());
            for (var e : c.getCacheExtension().entrySet()) {
                String v = e.getValue();
                append(sb, e.getKey() + (v == null || v.isEmpty() ? "" : "=" + v));
            }
            return sb.toString();
        }
        private static void append(StringBuilder sb, String v) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(v);
        }
        /** {@code directive}, or {@code directive="f1,f2"} when it is restricted to header fields. */
        private static void appendWithFields(StringBuilder sb, String directive, java.util.List<String> fields) {
            if (fields.isEmpty()) append(sb, directive);
            else append(sb, directive + "=\"" + String.join(",", fields) + "\"");
        }
    }

    private static final class LinkDelegate implements HeaderDelegate<jakarta.ws.rs.core.Link> {
        @Override public jakarta.ws.rs.core.Link fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            // Format: <uri>; rel=xxx; title="yyy"
            String trimmed = s.trim();
            int gt = trimmed.indexOf('>');
            String uri = trimmed.startsWith("<") && gt > 0 ? trimmed.substring(1, gt) : trimmed;
            jakarta.ws.rs.core.Link.Builder b = jakarta.ws.rs.core.Link.fromUri(uri);
            if (gt > 0 && gt < trimmed.length() - 1) {
                forEachLinkParam(trimmed.substring(gt + 1), b::param);
            }
            return b.build();
        }
        @Override public String toString(jakarta.ws.rs.core.Link l) {
            if (l == null) throw new IllegalArgumentException("value is null");
            StringBuilder sb = new StringBuilder("<").append(l.getUri()).append('>');
            appendLinkParams(sb, l.getParams());
            return sb.toString();
        }
    }

    private static final class DateDelegate implements HeaderDelegate<java.util.Date> {
        // Immutable and thread-safe (no synchronized, virtual-thread friendly) —
        // IMF-fixdate (RFC 9110 §5.6.7), always GMT.
        private static final java.time.format.DateTimeFormatter FMT =
                java.time.format.DateTimeFormatter.ofPattern(
                        "EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US);
        @Override public java.util.Date fromString(String s) {
            if (s == null) throw new IllegalArgumentException("value is null");
            try {
                return java.util.Date.from(java.time.LocalDateTime.parse(s, FMT)
                        .toInstant(java.time.ZoneOffset.UTC));
            } catch (java.time.format.DateTimeParseException _) { return null; }
        }
        @Override public String toString(java.util.Date d) {
            return FMT.format(d.toInstant().atOffset(java.time.ZoneOffset.UTC));
        }
    }

    /** The name of a {@code name=value} attribute, or the whole trimmed attribute when it has no '='. */
    private static String attributeName(String attribute, int eq) {
        return eq < 0 ? attribute : attribute.substring(0, eq).trim();
    }

    /** The unquoted value of a {@code name=value} attribute, or "" when it has no '='. */
    private static String attributeValue(String attribute, int eq) {
        return eq < 0 ? "" : stripQuotes(attribute.substring(eq + 1).trim());
    }

    /** {@code v} as an int, or {@code fallback} when it is not a number. */
    private static int parseIntOr(String v, int fallback) {
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    private static String stripQuotes(String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }
    /** The characters a token excludes besides the controls and the space (RFC 9110 §5.6.2). */
    private static final String SEPARATORS = "()<>@,;:\\\"/[]?={}";

    /**
     * The parameters of a link-value (RFC 8288 §3), as {@code ;name="value"}: each name a token, each value a
     * quoted-string with its {@code \} and {@code "} escaped (RFC 9110 §5.6.4). Refused: a name that is no token, and a
     * value holding a control character other than a tab. A {@code "} in a value ended the quoted string, so a client's
     * title could add parameters or link-values of its own (vidocq-security-scans#130); the message names the part,
     * never the value.
     */
    private static void appendLinkParams(StringBuilder sb, java.util.Map<String, String> params) {
        for (var e : params.entrySet()) {
            String name = e.getKey();
            if (!isToken(name)) throw new IllegalArgumentException("The name of a link parameter is no token");
            sb.append(';').append(name).append('=');
            appendQuoted(sb, name, e.getValue() == null ? "" : e.getValue());
        }
    }

    /** Appends {@code value} as a quoted-string; a control character other than a tab is refused. */
    private static void appendQuoted(StringBuilder sb, String name, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < ' ' && c != '\t') || c == 0x7f) {
                throw new IllegalArgumentException("The link parameter " + name + " holds a control character");
            }
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }

    /**
     * Reads the {@code ;name=value} parameters that follow the URI of a link-value: a value is a token or a
     * quoted-string, whose {@code \} escapes are undone, so a {@code ;} or a {@code "} it holds stays in it. A
     * parameter with no value is skipped.
     */
    private static void forEachLinkParam(String rest, java.util.function.BiConsumer<String, String> put) {
        int i = rest.indexOf(';');
        while (i >= 0 && i < rest.length()) {
            i = readLinkParam(rest, i + 1, put);
        }
    }

    /** Reads the parameter that starts at {@code start}; returns the index of the {@code ;} after it, or -1. */
    private static int readLinkParam(String rest, int start, java.util.function.BiConsumer<String, String> put) {
        int end = start;
        while (end < rest.length() && rest.charAt(end) != '=' && rest.charAt(end) != ';') end++;
        if (end >= rest.length()) return -1;
        if (rest.charAt(end) == ';') return end;
        String name = rest.substring(start, end).trim();
        int from = end + 1;
        while (from < rest.length() && (rest.charAt(from) == ' ' || rest.charAt(from) == '\t')) from++;
        StringBuilder value = new StringBuilder();
        int next = from < rest.length() && rest.charAt(from) == '"'
                ? readQuoted(rest, from + 1, value)
                : readToken(rest, from, value);
        if (!name.isEmpty()) put.accept(name, value.toString());
        return next;
    }

    /** Reads a quoted-string from past its opening quote, its escapes undone; returns the next {@code ;}, or -1. */
    private static int readQuoted(String rest, int from, StringBuilder value) {
        int v = from;
        while (v < rest.length() && rest.charAt(v) != '"') {
            if (rest.charAt(v) == '\\' && v + 1 < rest.length()) v++;
            value.append(rest.charAt(v++));
        }
        return rest.indexOf(';', v);
    }

    /** Reads a token, its spaces stripped; returns the next {@code ;}, or -1. */
    private static int readToken(String rest, int from, StringBuilder value) {
        int next = rest.indexOf(';', from);
        value.append(rest.substring(from, next < 0 ? rest.length() : next).strip());
        return next;
    }

    private static boolean isToken(String name) {
        if (name == null || name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= ' ' || c >= 0x7f || SEPARATORS.indexOf(c) >= 0) return false;
        }
        return true;
    }

    /**
     * RFC 6265 §4.1.1: the name of a cookie is a token. Refused otherwise: a {@code ;} or a {@code =} in it would end
     * the pair early, and the rest would be read as attributes (vidocq-security-scans#129).
     */
    private static String cookieName(String name) {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("A cookie has no name");
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= ' ' || c >= 0x7f || SEPARATORS.indexOf(c) >= 0) {
                throw new IllegalArgumentException("The name of a cookie is no token");
            }
        }
        return name;
    }

    /**
     * The value or an attribute of a cookie, quoted when it holds a space or a comma, as before. Refused when it holds
     * a {@code ;} or a control character: a user agent splits {@code Set-Cookie} on {@code ;} whatever the quotes
     * (RFC 6265 §5.2), so the rest would be read as attributes of its own ({@code Domain}, {@code Path},
     * {@code SameSite}); the message names the part, never the value (vidocq-security-scans#129).
     */
    private static String cookieText(String part, String v) {
        if (v == null) return "";
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == ';' || c < ' ' || c == 0x7f) {
                throw new IllegalArgumentException("The " + part + " of a cookie holds a ';' or a control character");
            }
        }
        return quoteIfNeeded(v);
    }

    private static String quoteIfNeeded(String v) {
        if (v == null) return "";
        if (v.contains(" ") || v.contains(";") || v.contains(",")) return "\"" + v + "\"";
        return v;
    }

    /** Stub {@link Variant.VariantListBuilder} — collecte media types/langs/encodings
     *  et produit le produit cartésien via {@link #build()}. */
    private static final class StubVariantListBuilder extends Variant.VariantListBuilder {
        private final java.util.List<Variant> variants = new java.util.ArrayList<>();
        private final java.util.List<MediaType> mediaTypes = new java.util.ArrayList<>();
        private final java.util.List<java.util.Locale> languages = new java.util.ArrayList<>();
        private final java.util.List<String> encodings = new java.util.ArrayList<>();

        @Override public java.util.List<Variant> build() {
            add();
            java.util.List<Variant> built = java.util.List.copyOf(variants);
            // The Javadoc resets the builder to an empty state after build() (CASSINI-016).
            variants.clear();
            return built;
        }

        @Override public Variant.VariantListBuilder add() {
            if (mediaTypes.isEmpty() && languages.isEmpty() && encodings.isEmpty()) return this;
            java.util.List<MediaType> mts = mediaTypes.isEmpty() ? java.util.Collections.singletonList(null) : mediaTypes;
            java.util.List<java.util.Locale> ls = languages.isEmpty() ? java.util.Collections.singletonList(null) : languages;
            java.util.List<String> encs = encodings.isEmpty() ? java.util.Collections.singletonList(null) : encodings;
            for (MediaType m : mts) {
                for (java.util.Locale l : ls) {
                    for (String e : encs) variants.add(new Variant(m, l, e));
                }
            }
            mediaTypes.clear(); languages.clear(); encodings.clear();
            return this;
        }

        @Override public Variant.VariantListBuilder languages(java.util.Locale... langs) {
            java.util.Collections.addAll(languages, langs);
            return this;
        }
        @Override public Variant.VariantListBuilder encodings(String... enc) {
            java.util.Collections.addAll(encodings, enc);
            return this;
        }
        @Override public Variant.VariantListBuilder mediaTypes(MediaType... mts) {
            java.util.Collections.addAll(mediaTypes, mts);
            return this;
        }
    }

    /** Stub {@link Link.Builder} minimal: captures uri / rel / params, builds
     *  a Link returning exactly what was given. Sufficient for TCK tests that
     *  build a Link without checking its serialization to pass. */
    private static final class StubLinkBuilder implements Link.Builder {
        private java.net.URI uri;
        private jakarta.ws.rs.core.UriBuilder uriBuilder;
        private java.net.URI baseUri;
        private final java.util.Map<String, String> params = new java.util.LinkedHashMap<>();

        @Override public Link.Builder link(Link link) {
            this.uri = link.getUri();
            params.clear();
            params.putAll(link.getParams());
            return this;
        }
        @Override public Link.Builder link(String link) {
            // §4.3.4 : parse un Link-format header (<uri>;rel=...;title=...).
            if (link == null) throw new IllegalArgumentException("link");
            String s = link.trim();
            params.clear();
            int gt = s.indexOf('>');
            if (s.startsWith("<") && gt > 0) {
                // Format: <uri>; ... — URI must be non-empty; characters
                // after '>' must not contain other '<' or '>'.
                if (gt == 1) throw new IllegalArgumentException("empty URI in Link: " + RequestText.excerpt(link));
                if (s.indexOf('<', 1) >= 0 || s.indexOf('>', gt + 1) >= 0) {
                    throw new IllegalArgumentException("malformed Link header: " + RequestText.excerpt(link));
                }
                uri(s.substring(1, gt));
                putParams(gt + 1 < s.length() ? s.substring(gt + 1) : "");
            } else {
                uri(s);
            }
            return this;
        }
        /** Adds the {@code ;name=value} parameters that follow the URI of a Link header. */
        private void putParams(String rest) {
            forEachLinkParam(rest, params::put);
        }
        @Override public Link.Builder uri(java.net.URI uri) {
            if (uri == null) throw new IllegalArgumentException("uri");
            // Validation deferred to build() so malformed URIs
            // throw UriBuilderException (§4.3.4) instead of IAE.
            this.uri = uri;
            return this;
        }
        @Override public Link.Builder uri(String uri) {
            if (uri == null) throw new IllegalArgumentException("uri");
            // JAX-RS templates {name} are not valid for java.net.URI.
            // Encode them as %7Bname%7D while parsing, then restore
            // the original form in the stored URI if it remains templated.
            if (uri.indexOf('{') >= 0 || uri.indexOf('}') >= 0) {
                String encoded = uri.replace("{", "%7B").replace("}", "%7D");
                try {
                    java.net.URI u = new java.net.URI(encoded);
                    return uri(u);
                } catch (java.net.URISyntaxException e) {
                    throw new IllegalArgumentException(e);
                }
            }
            try { return uri(new java.net.URI(uri)); }
            catch (java.net.URISyntaxException e) { throw new IllegalArgumentException(e); }
        }
        @Override public Link.Builder baseUri(java.net.URI uri) { this.baseUri = uri; return this; }
        @Override public Link.Builder baseUri(String uri) { this.baseUri = java.net.URI.create(uri); return this; }
        @Override public Link.Builder uriBuilder(jakarta.ws.rs.core.UriBuilder ub) { this.uriBuilder = ub; return this; }
        @Override public Link.Builder rel(String rel) {
            if (rel == null) throw new IllegalArgumentException("rel");
            String existing = params.get("rel");
            params.put("rel", existing == null ? rel : existing + " " + rel);
            return this;
        }
        @Override public Link.Builder param(String name, String value) {
            if (name == null) throw new IllegalArgumentException("name");
            params.put(name, value);
            return this;
        }
        @Override public Link.Builder title(String t) { params.put("title", t); return this; }
        @Override public Link.Builder type(String t) { params.put("type", t); return this; }

        @Override public Link build(Object... values) {
            if (values == null) throw new IllegalArgumentException("values");
            String uriStr;
            if (uri != null) uriStr = uri.toString();
            else if (uriBuilder != null) uriStr = uriBuilder.build(values).toString();
            else uriStr = "";
            String decoded = uriStr.replace("%7B", "{").replace("%7D", "}")
                .replace("%7b", "{").replace("%7d", "}");
            String substituted = substituteTemplates(decoded, values);
            // §4.3.4: unresolved template → IAE (not UriBuilderException).
            if (substituted.indexOf('{') >= 0) {
                throw new IllegalArgumentException(
                    "value not supplied for template in link uri: " + decoded);
            }
            // §4.3.4: malformed URI → UriBuilderException.
            java.net.URI effective;
            try {
                effective = new java.net.URI(substituted);
            } catch (java.net.URISyntaxException e) {
                throw new jakarta.ws.rs.core.UriBuilderException(e);
            }
            if (baseUri != null) effective = baseUri.resolve(effective);
            if (effective.getScheme() != null && effective.getAuthority() != null
                && effective.getHost() == null && !effective.getRawAuthority().isEmpty()) {
                throw new jakarta.ws.rs.core.UriBuilderException("malformed URI: " + effective);
            }
            // LinkedHashMap: preserves the insertion order of params
            // (unlike Map.copyOf which does not guarantee it).
            return new StubLink(effective, java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(params)));
        }

        @Override public Link buildRelativized(java.net.URI base, Object... values) {
            if (base == null) throw new IllegalArgumentException("base");
            Link l = build(values);
            java.net.URI rel = base.relativize(l.getUri());
            return new StubLink(rel, l.getParams());
        }

        /** The name of the template between the braces at {@code open} and {@code close}, without its regex. */
        private static String templateName(String tpl, int open, int close) {
            String name = tpl.substring(open + 1, close).trim();
            int colon = name.indexOf(':');
            return colon < 0 ? name : name.substring(0, colon).trim();
        }

        /**
         * A template value as data (RFC 3986 §2.1): every byte but an unreserved one is percent-encoded, so that a value
         * ends no path segment, starts no query or fragment and no authority, and a {@code %} in it is its own.
         */
        private static String encodedValue(Object value) {
            byte[] bytes = String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder(bytes.length);
            for (byte b : bytes) {
                int c = b & 0xff;
                boolean unreserved = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                        || c == '-' || c == '.' || c == '_' || c == '~';
                if (unreserved) {
                    out.append((char) c);
                } else {
                    out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                            .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
                }
            }
            return out.toString();
        }

        private static String substituteTemplates(String tpl, Object[] values) {
            if (tpl.indexOf('{') < 0) return tpl;
            StringBuilder out = new StringBuilder();
            int i = 0;
            int pos = 0;
            java.util.Map<String, Object> seen = new java.util.LinkedHashMap<>();
            while (i < tpl.length()) {
                char c = tpl.charAt(i);
                int end = c == '{' ? tpl.indexOf('}', i) : -1;
                if (c != '{') {
                    out.append(c);
                    i++;
                } else if (end < 0) {
                    out.append(tpl, i, tpl.length());
                    i = tpl.length();
                } else {
                    String name = templateName(tpl, i, end);
                    if (seen.containsKey(name)) out.append(encodedValue(seen.get(name)));
                    else if (pos < values.length) { Object val = values[pos++]; seen.put(name, val); out.append(encodedValue(val)); }
                    else out.append('{').append(tpl, i + 1, end).append('}');
                    i = end + 1;
                }
            }
            return out.toString();
        }
    }

    private static final class StubLink extends Link {
        private final java.net.URI uri;
        private final java.util.Map<String, String> params;

        StubLink(java.net.URI uri, java.util.Map<String, String> params) {
            this.uri = uri;
            this.params = params;
        }
        @Override public java.net.URI getUri() { return uri; }
        @Override public jakarta.ws.rs.core.UriBuilder getUriBuilder() { return new CassiniUriBuilder().uri(uri); }
        @Override public String getRel() { return params.get("rel"); }
        @Override public java.util.List<String> getRels() {
            String r = params.get("rel");
            return r == null ? java.util.List.of() : java.util.List.of(r.split("\\s+"));
        }
        @Override public String getTitle() { return params.get("title"); }
        @Override public String getType() { return params.get("type"); }
        @Override public java.util.Map<String, String> getParams() { return params; }
        @Override public String toString() {
            StringBuilder sb = new StringBuilder("<").append(uri).append('>');
            appendLinkParams(sb, params);
            return sb.toString();
        }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Link l)) return false;
            return java.util.Objects.equals(uri, l.getUri())
                && java.util.Objects.equals(params, l.getParams());
        }
        @Override public int hashCode() {
            return java.util.Objects.hash(uri, params);
        }
    }
}
// JAX-RS templates {name} are not valid for java.net.URI.
// Encode them as %7Bname%7D while parsing, then restore
// the original form in the stored URI if it remains templated.

