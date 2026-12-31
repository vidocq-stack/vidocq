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
package io.vidocq.jakartaee.foy.internal.session;

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.http.CookieCodec;
import jakarta.servlet.SessionCookieConfig;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Configuration of session cookies (Servlet 6.1 §7.1.2). Setters are not
 * valid only during the initialization phase of {@link VidocqServletContext}
 * (§4.4) — subsequent calls throw {@link IllegalStateException}.
 */
public final class VidocqSessionCookieConfig implements SessionCookieConfig {

    private static final String SESSION_COOKIE_NAME = "session cookie name";
    private static final String COMMENT = "comment";
    /** The attributes of the dedicated setters, as {@link #getAttributes} spells them. */
    private static final List<String> DEDICATED = List.of("Domain", "Path", "Max-Age", "Secure", "HttpOnly");
    private static final Set<String> DEDICATED_LOWER = DEDICATED.stream()
            .map(n -> n.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());

    private final VidocqServletContext ctx;
    private String name = "JSESSIONID";
    private String domain;
    private String path;
    private int maxAge = -1;
    /**
     * The attributes set by name, their names case-insensitive (the {@code SessionCookieConfig} Javadoc): another
     * spelling of a name replaces its value and keeps the spelling first set (BUG-20261216-01).
     */
    private final Map<String, String> attributes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    public VidocqSessionCookieConfig(VidocqServletContext ctx) {
        this.ctx = ctx;
    }

    private void checkNotInitialized() {
        if (ctx.isInitializedInternal()) {
            throw new IllegalStateException("ServletContext already initialized");
        }
    }

    @Override public String getName() { return name; }
    /**
     * Refuses, with an {@link IllegalArgumentException}, a name the session cookie cannot carry: refused only when
     * the cookie is created, it would fail every response that carries one (BUG-20261216-01).
     */
    @Override public void setName(String name) {
        checkNotInitialized();
        this.name = CookieCodec.checkCookieName(SESSION_COOKIE_NAME, name);
    }
    @Override public String getDomain() { return domain; }
    @Override public void setDomain(String domain) {
        checkNotInitialized();
        CookieCodec.checkAttributeValue("session cookie domain", domain);
        this.domain = domain;
    }
    @Override public String getPath() { return path; }
    @Override public void setPath(String path) {
        checkNotInitialized();
        CookieCodec.checkAttributeValue("session cookie path", path);
        this.path = path;
    }
    @Override public int getMaxAge() { return maxAge; }
    @Override public void setMaxAge(int maxAge) { checkNotInitialized(); this.maxAge = maxAge; }

    private boolean secure;
    private boolean secureExplicit;
    private boolean httpOnly = true;
    private boolean httpOnlyExplicit;
    @Override public boolean isSecure() { return secure; }
    @Override public void setSecure(boolean secure) {
        checkNotInitialized();
        this.secure = secure;
        this.secureExplicit = true;
    }

    /**
     * {@code true} once the application chose the {@code Secure} flag ({@link #setSecure},
     * {@code <secure>} in the descriptor, or a {@code Secure} attribute); otherwise the container
     * marks the session cookie {@code Secure} exactly when the request is secure (section 7.1.1).
     */
    public boolean isSecureExplicit() { return secureExplicit; }
    @Override public boolean isHttpOnly() { return httpOnly; }
    @Override public void setHttpOnly(boolean httpOnly) {
        checkNotInitialized();
        this.httpOnly = httpOnly;
        this.httpOnlyExplicit = true;
    }

    // Methods deprecated in Servlet 6.0 but still in the API.
    @SuppressWarnings("deprecation")
    @Override public String getComment() { return null; }
    @SuppressWarnings("deprecation")
    @Override public void setComment(String comment) { checkNotInitialized(); /* no-op — deprecated */ }

    /**
     * The value of the attribute {@code name}, whatever its case: a setting of a dedicated setter ({@code Domain},
     * {@code Path}, {@code Max-Age}, and {@code Secure} or {@code HttpOnly} once the application chose them, as
     * {@code "true"} or {@code "false"}), otherwise an attribute set by name; {@code Comment} is always {@code null}.
     */
    @Override public String getAttribute(String name) {
        if (name == null) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        if (DEDICATED_LOWER.contains(lower)) return dedicated(lower);
        return COMMENT.equals(lower) ? null : attributes.get(name);
    }

    /** Every attribute {@link #getAttribute} answers, read-only, its keys case-insensitive (BUG-20261216-01). */
    @Override public Map<String, String> getAttributes() {
        Map<String, String> all = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String spelling : DEDICATED) {
            String value = dedicated(spelling.toLowerCase(Locale.ROOT));
            if (value != null) all.put(spelling, value);
        }
        all.putAll(attributes);
        return Collections.unmodifiableMap(all);
    }

    /**
     * The attributes set by name alone, without those of the dedicated setters: the ones the session cookie copies
     * as they are, read-only.
     */
    public Map<String, String> customAttributes() {
        return Collections.unmodifiableMap(attributes);
    }

    @Override public void setAttribute(String name, String value) {
        checkNotInitialized();
        if (name == null) throw new IllegalArgumentException("name is null");
        // Refused here rather than when the cookie is serialised, which would fail every response
        // carrying a session cookie (BUG-20261212-14, BUG-20261216-01).
        CookieCodec.checkAttributeName("session cookie attribute name", name);
        CookieCodec.checkAttributeValue("session cookie attribute", value);
        // Kept consistent with the dedicated getters (SessionCookieConfig.setAttribute Javadoc).
        switch (name.toLowerCase(Locale.ROOT)) {
            case "name" -> this.name = CookieCodec.checkCookieName(SESSION_COOKIE_NAME, value);
            case "domain" -> this.domain = value;
            case "path" -> this.path = value;
            case "max-age" -> this.maxAge = value == null ? -1 : Integer.parseInt(value);
            case "secure" -> {
                this.secure = flag(value);
                this.secureExplicit = true;
            }
            case "httponly" -> {
                this.httpOnly = flag(value);
                this.httpOnlyExplicit = true;
            }
            default -> putAttribute(name, value);
        }
    }

    /** An attribute set by name; a {@code null} value removes it, as {@code Cookie.setAttribute} does. */
    private void putAttribute(String name, String value) {
        if (value == null) attributes.remove(name);
        else attributes.put(name, value);
    }

    /**
     * A flag attribute's value as a {@code Set-Cookie} header has it: on when empty or {@code true} (any case), off
     * otherwise (BUG-20261216-01).
     */
    private static boolean flag(String value) {
        return value != null && (value.isEmpty() || Boolean.parseBoolean(value));
    }

    /** The value of the dedicated setting {@code lower} (one of {@link #DEDICATED}, lower-case), or {@code null}. */
    private String dedicated(String lower) {
        return switch (lower) {
            case "domain" -> domain;
            case "path" -> path;
            case "max-age" -> maxAge == -1 ? null : String.valueOf(maxAge);
            case "secure" -> secureExplicit ? String.valueOf(secure) : null;
            case "httponly" -> httpOnlyExplicit ? String.valueOf(httpOnly) : null;
            default -> null;
        };
    }
}
