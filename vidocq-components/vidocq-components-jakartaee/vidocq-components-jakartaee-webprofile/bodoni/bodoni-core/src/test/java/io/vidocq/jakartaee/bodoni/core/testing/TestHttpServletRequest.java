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

package io.vidocq.jakartaee.bodoni.core.testing;

import java.io.BufferedReader;
import java.security.Principal;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletConnection;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.Part;

/**
 * An {@link HttpServletRequest} double: attributes, parameters, character encoding, a
 * context path (default {@code /app}), a servlet path (default {@code /page.jsp}), a session (present by default, see {@link #withoutSession()}), locales with their {@code Accept-Language}
 * header (see {@link #withoutAcceptLanguage(Locale)}), other headers (see
 * {@link #header(String, String)}), cookies (see {@link #cookies(Cookie...)}) and request
 * dispatchers configured through {@link #dispatchers()}. Everything else throws
 * {@link UnsupportedOperationException}.
 */
public class TestHttpServletRequest implements HttpServletRequest {

    private static final String ACCEPT_LANGUAGE = "Accept-Language";

    private final TestServletContext context;
    private TestHttpSession session;
    private List<Locale> locales = List.of(Locale.US);
    private boolean acceptLanguage = true;
    private final Map<String, Object> attributes = new LinkedHashMap<>();
    private final Map<String, String[]> parameters = new LinkedHashMap<>();
    private final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private Cookie[] cookies;
    private final TestDispatchers dispatchers = new TestDispatchers();
    private String contextPath = "/app";
    private String servletPath = "/page.jsp";
    private String characterEncoding;

    public TestHttpServletRequest(TestServletContext context) {
        this.context = context;
        this.session = new TestHttpSession(context);
    }

    /**
     * Starts without a session: {@code getSession(false)} returns {@code null} until
     * {@code getSession()} or {@code getSession(true)} creates and records one.
     */
    public TestHttpServletRequest withoutSession() {
        this.session = null;
        return this;
    }

    /** Whether a session currently exists. */
    public boolean hasSession() {
        return session != null;
    }

    /**
     * Sets the locales returned by {@code getLocales()}, most preferred first, as if the
     * client sent them in an {@code Accept-Language} header.
     */
    public TestHttpServletRequest setLocales(Locale... locales) {
        this.locales = List.of(locales);
        this.acceptLanguage = true;
        return this;
    }

    /**
     * Models a request without an {@code Accept-Language} header, as a container sees it:
     * {@code getHeader("Accept-Language")} is {@code null} and {@code getLocales()} returns
     * the server's default locale alone (Servlet API Javadoc).
     */
    public TestHttpServletRequest withoutAcceptLanguage(Locale serverDefault) {
        this.locales = List.of(serverDefault);
        this.acceptLanguage = false;
        return this;
    }

    /** Changes the context path. */
    public TestHttpServletRequest contextPath(String path) {
        this.contextPath = path;
        return this;
    }

    /** Changes the servlet path, the context-relative path of the current page. */
    public TestHttpServletRequest servletPath(String path) {
        this.servletPath = path;
        return this;
    }

    /** Sets (replaces) a request parameter. */
    public TestHttpServletRequest parameter(String name, String... values) {
        parameters.put(name, values);
        return this;
    }

    /**
     * Sets (replaces) a header other than {@code Accept-Language}, which follows the
     * locales; header names are case-insensitive.
     */
    public TestHttpServletRequest header(String name, String value) {
        headers.put(name, value);
        return this;
    }

    /** Sets the cookies the client sent, in order; none makes {@code getCookies()} return {@code null}. */
    public TestHttpServletRequest cookies(Cookie... cookies) {
        this.cookies = cookies.length == 0 ? null : cookies.clone();
        return this;
    }

    /** Dispatcher behaviours served by {@code getRequestDispatcher(path)}. */
    public TestDispatchers dispatchers() {
        return dispatchers;
    }

    @Override
    public String getContextPath() {
        return contextPath;
    }

    @Override
    public RequestDispatcher getRequestDispatcher(String path) {
        return dispatchers.get(path);
    }

    @Override
    public ServletContext getServletContext() {
        return context;
    }

    @Override
    public HttpSession getSession() {
        return getSession(true);
    }

    @Override
    public HttpSession getSession(boolean create) {
        if (session == null && create) {
            session = new TestHttpSession(context);
        }
        return session;
    }

    @Override
    public Object getAttribute(String name) {
        return attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames() {
        return Collections.enumeration(attributes.keySet().stream().toList());
    }

    @Override
    public void setAttribute(String name, Object o) {
        if (o == null) {
            attributes.remove(name);
        } else {
            attributes.put(name, o);
        }
    }

    @Override
    public void removeAttribute(String name) {
        attributes.remove(name);
    }

    @Override
    public String getCharacterEncoding() {
        return characterEncoding;
    }

    @Override
    public void setCharacterEncoding(String env) {
        this.characterEncoding = env;
    }

    @Override
    public String getParameter(String name) {
        String[] values = parameters.get(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    @Override
    public Enumeration<String> getParameterNames() {
        return Collections.enumeration(parameters.keySet().stream().toList());
    }

    @Override
    public String[] getParameterValues(String name) {
        String[] values = parameters.get(name);
        return values == null ? null : values.clone();
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        return Collections.unmodifiableMap(parameters);
    }

    @Override
    public String getAuthType() {
        throw nope();
    }

    @Override
    public Cookie[] getCookies() {
        return cookies == null ? null : cookies.clone();
    }

    @Override
    public long getDateHeader(String name) {
        throw nope();
    }

    @Override
    public String getHeader(String name) {
        if (!ACCEPT_LANGUAGE.equalsIgnoreCase(name)) {
            return headers.get(name);
        }
        if (!acceptLanguage) {
            return null;
        }
        return locales.stream().map(Locale::toLanguageTag).collect(Collectors.joining(","));
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
        String value = getHeader(name);
        return Collections.enumeration(value == null ? List.of() : List.of(value));
    }

    @Override
    public Enumeration<String> getHeaderNames() {
        throw nope();
    }

    @Override
    public int getIntHeader(String name) {
        throw nope();
    }

    @Override
    public String getMethod() {
        throw nope();
    }

    @Override
    public String getPathInfo() {
        throw nope();
    }

    @Override
    public String getPathTranslated() {
        throw nope();
    }

    @Override
    public String getQueryString() {
        throw nope();
    }

    @Override
    public String getRemoteUser() {
        throw nope();
    }

    @Override
    public boolean isUserInRole(String role) {
        throw nope();
    }

    @Override
    public Principal getUserPrincipal() {
        throw nope();
    }

    @Override
    public String getRequestedSessionId() {
        throw nope();
    }

    @Override
    public String getRequestURI() {
        throw nope();
    }

    @Override
    public StringBuffer getRequestURL() {
        throw nope();
    }

    @Override
    public String getServletPath() {
        return servletPath;
    }

    @Override
    public String changeSessionId() {
        throw nope();
    }

    @Override
    public boolean isRequestedSessionIdValid() {
        throw nope();
    }

    @Override
    public boolean isRequestedSessionIdFromCookie() {
        throw nope();
    }

    @Override
    public boolean isRequestedSessionIdFromURL() {
        throw nope();
    }

    @Override
    public boolean authenticate(HttpServletResponse response) {
        throw nope();
    }

    @Override
    public void login(String username, String password) {
        throw nope();
    }

    @Override
    public void logout() {
        throw nope();
    }

    @Override
    public Collection<Part> getParts() {
        throw nope();
    }

    @Override
    public Part getPart(String name) {
        throw nope();
    }

    @Override
    public <T extends HttpUpgradeHandler> T upgrade(Class<T> handlerClass) {
        throw nope();
    }

    @Override
    public int getContentLength() {
        throw nope();
    }

    @Override
    public long getContentLengthLong() {
        throw nope();
    }

    @Override
    public String getContentType() {
        throw nope();
    }

    @Override
    public ServletInputStream getInputStream() {
        throw nope();
    }

    @Override
    public String getProtocol() {
        throw nope();
    }

    @Override
    public String getScheme() {
        throw nope();
    }

    @Override
    public String getServerName() {
        throw nope();
    }

    @Override
    public int getServerPort() {
        throw nope();
    }

    @Override
    public BufferedReader getReader() {
        throw nope();
    }

    @Override
    public String getRemoteAddr() {
        throw nope();
    }

    @Override
    public String getRemoteHost() {
        throw nope();
    }

    @Override
    public Locale getLocale() {
        return locales.isEmpty() ? Locale.getDefault() : locales.get(0);
    }

    @Override
    public Enumeration<Locale> getLocales() {
        return Collections.enumeration(locales);
    }

    @Override
    public boolean isSecure() {
        throw nope();
    }

    @Override
    public int getRemotePort() {
        throw nope();
    }

    @Override
    public String getLocalName() {
        throw nope();
    }

    @Override
    public String getLocalAddr() {
        throw nope();
    }

    @Override
    public int getLocalPort() {
        throw nope();
    }

    @Override
    public AsyncContext startAsync() {
        throw nope();
    }

    @Override
    public AsyncContext startAsync(ServletRequest servletRequest, ServletResponse servletResponse) {
        throw nope();
    }

    @Override
    public boolean isAsyncStarted() {
        throw nope();
    }

    @Override
    public boolean isAsyncSupported() {
        throw nope();
    }

    @Override
    public AsyncContext getAsyncContext() {
        throw nope();
    }

    @Override
    public DispatcherType getDispatcherType() {
        throw nope();
    }

    @Override
    public String getRequestId() {
        throw nope();
    }

    @Override
    public String getProtocolRequestId() {
        throw nope();
    }

    @Override
    public ServletConnection getServletConnection() {
        throw nope();
    }

    private static UnsupportedOperationException nope() {
        return new UnsupportedOperationException("not needed by Bodoni tests");
    }
}
