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
package io.vidocq.jakartaee.foy.internal.security;

import io.vidocq.jakartaee.foy.internal.bridge.HttpServletRequestImpl;
import io.vidocq.jakartaee.foy.internal.listener.ListenerFailures;
import io.vidocq.jakartaee.foy.internal.security.ConstraintTable.Decision;
import io.vidocq.jakartaee.foy.internal.session.HttpSessionImpl;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.spi.log.WarningLimiter;
import io.vidocq.jakartaee.foy.spi.security.AccessControl;
import io.vidocq.jakartaee.foy.spi.security.Identity;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The security of one web application at request time: its compiled constraints, its
 * authentication mechanism and the embedder's settings. The bridge calls {@link #admit} for every
 * REQUEST dispatch, on the canonical path, before any target. Forward, include, error and async
 * dispatches are never checked again (section 13.8).
 */
public final class WebSecurity {

    private static final System.Logger LOG = System.getLogger(WebSecurity.class.getName());

    /** Reason codes of the security audit log ({@link SecurityAudit}) for a request this class refuses. */
    private static final String EXCLUDED_RESOURCE = "excluded";
    private static final String ROLE = "role";
    private static final String UNAUTHENTICATED = "unauthenticated";
    private static final String POLICY = "policy";
    private static final String INSECURE_TRANSPORT = "insecure-transport";
    private static final String CROSS_SITE = "cross-site";

    private final ConstraintTable constraints;
    private final Authenticator authenticator;
    private final SecuritySettings settings;
    private final boolean refuseAll;
    /** Whether a login posted from another site is refused (BUG-20261219-52, {@link LoginOrigin}). */
    private final boolean loginOriginCheck;
    /** Holds back the WARNING lines of the logins {@link #loginOriginCheck} refuses: a page can post them at will. */
    private final WarningLimiter refusedLogins = new WarningLimiter();
    /** Set once the unconfigured context has explained, once, why it refuses every request. */
    private final AtomicBoolean warned = new AtomicBoolean();
    /** Set once a failure of the {@link AccessControl} in {@link #guards} was logged. */
    private final AtomicBoolean policyFailureReported = new AtomicBoolean();

    /**
     * The security of a context the deployer has not configured: it fails closed. Every request
     * answers 403 and no login is possible, so a context built outside {@code WebAppDeployer}
     * never admits a request it was not explicitly told to admit. Each context gets its own
     * instance, which logs one WARNING on its first refused request.
     */
    public static WebSecurity unconfigured() {
        return new WebSecurity(ConstraintTable.EMPTY, new DenyingAuthenticator("NONE"), SecuritySettings.DEFAULTS, true,
                true);
    }

    /** {@code true} for the fail-closed security of an unconfigured context. */
    public boolean refusesEveryRequest() { return refuseAll; }

    /** The security of an application whose login action refuses a login posted from another site. */
    public WebSecurity(ConstraintTable constraints, Authenticator authenticator, SecuritySettings settings) {
        this(constraints, authenticator, settings, true);
    }

    /**
     * @param loginOriginCheck whether the login action refuses a login posted from another site
     *                         ({@link LoginOrigin}); the context parameter {@value LoginOrigin#CHECK_PARAMETER}
     *                         turns it off
     */
    public WebSecurity(ConstraintTable constraints, Authenticator authenticator, SecuritySettings settings,
                       boolean loginOriginCheck) {
        this(constraints, authenticator, settings, false, loginOriginCheck);
    }

    private WebSecurity(ConstraintTable constraints, Authenticator authenticator, SecuritySettings settings,
                        boolean refuseAll, boolean loginOriginCheck) {
        this.constraints = Objects.requireNonNull(constraints, "constraints");
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.refuseAll = refuseAll;
        this.loginOriginCheck = loginOriginCheck;
    }

    /** No constraint, BASIC over the settings' store: chosen explicitly (tests, a bridge built by hand). */
    public static WebSecurity permitAll(SecuritySettings settings) {
        return new WebSecurity(ConstraintTable.EMPTY,
                new BasicAuthenticator(settings.identityStore(), BasicAuthenticator.DEFAULT_REALM), settings);
    }

    /** The mechanism a {@code login-config} names; none or no {@code auth-method} means BASIC (section 13.6). */
    public static Authenticator authenticatorFor(LoginConfigDef loginConfig, IdentityStore store) {
        String method = loginConfig == null || loginConfig.authMethod() == null || loginConfig.authMethod().isBlank()
                ? "BASIC" : loginConfig.authMethod().trim().toUpperCase(Locale.ROOT);
        String realm = loginConfig == null || loginConfig.realmName() == null || loginConfig.realmName().isBlank()
                ? BasicAuthenticator.DEFAULT_REALM : loginConfig.realmName().trim();
        return switch (method) {
            case "BASIC" -> new BasicAuthenticator(store, realm);
            case "FORM" -> {
                if (loginConfig.formLoginPage() == null) {
                    LOG.log(System.Logger.Level.WARNING,
                            "FORM login-config without form-login-page; protected resources answer 403");
                }
                yield new FormAuthenticator(store, loginConfig.formLoginPage(), loginConfig.formErrorPage());
            }
            case "CLIENT-CERT" -> new ClientCertAuthenticator(store);
            default -> {
                LOG.log(System.Logger.Level.WARNING,
                        "auth-method {0} is not supported; protected resources answer 403", method);
                yield new DenyingAuthenticator(method);
            }
        };
    }

    public Authenticator authenticator() { return authenticator; }
    public SecuritySettings settings() { return settings; }

    /**
     * Whether {@link #admit} may do anything else than let a request for {@code canonicalPath} and
     * {@code method} through: a constraint gives it excluded or role-based access or a transport
     * guarantee, or it is the FORM login action. Asked before anything depends on whether a
     * resource exists there, so a protected path gets the same answer either way (BUG-20261212-19).
     * The fail-closed security of an unconfigured context is left out: it guards nothing in particular.
     * An installed {@link AccessControl} that refuses an anonymous caller the path guards it too, and so does one
     * that throws (BUG-20261216-01); a {@link RequestAuthentication} runtime is not asked, it needs the request.
     */
    public boolean guards(String canonicalPath, String method) {
        if (authenticator instanceof FormAuthenticator form && form.isLoginAction(canonicalPath)) return true;
        Decision decision = constraints.decide(canonicalPath, method);
        if (decision.access() != Decision.Access.UNCHECKED || decision.confidential()) return true;
        return refusesAnonymous(settings.accessControl(), canonicalPath, method);
    }

    /** Whether {@code control} ({@code null}: none installed) refuses, or fails to decide, an anonymous request. */
    private boolean refusesAnonymous(AccessControl control, String canonicalPath, String method) {
        if (control == null) return false;
        try {
            return !control.permits(canonicalPath, method, null, ConstraintTable.constraintsOf(constraints));
        } catch (RuntimeException failure) {
            reportPolicyFailure(failure);
            return true;
        }
    }

    /**
     * Logs, once for this context, that its {@link AccessControl} threw while {@link #guards} asked it: the paths it
     * fails on are then claimed by the application. Later failures are not logged, so a policy that keeps failing
     * cannot flood the log; the message names the exception's class only, never a request value.
     */
    private void reportPolicyFailure(RuntimeException failure) {
        if (policyFailureReported.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING, "the access control policy threw {0} when asked whether an"
                    + " anonymous caller may reach a path; such paths are kept by the application (fail closed),"
                    + " and later failures are not logged", failure.getClass().getName());
        }
    }

    /**
     * Whether a request for {@code canonicalPath} is a login action whose form the container should read before the
     * request begins the access of its session (BUG-20261214-27): the FORM login action, {@code j_security_check},
     * whenever the container's FORM mechanism or any {@link RequestAuthentication} runtime is installed (Jakarta
     * Security, whatever its mechanism: its FORM mechanism answers there; an application servlet mapped there then
     * gets an empty body). A session in use never makes room at the live session limit, so a login form
     * read while its session is in use would let a client that sends it slowly hold that session as long as it
     * likes. A login action refused for want of a confidential transport is not read: its credentials stay unread.
     */
    public boolean readsLoginFormFirst(String canonicalPath, boolean secure) {
        if (refuseAll || !answersLoginAction(canonicalPath)) return false;
        return secure || !constraints.decide(canonicalPath, "POST").confidential();
    }

    /**
     * Whether {@code canonicalPath} is a FORM login action a mechanism answers: {@code j_security_check} with the
     * container's FORM mechanism or any {@link RequestAuthentication} runtime installed.
     */
    private boolean answersLoginAction(String canonicalPath) {
        return canonicalPath.endsWith(FormAuthenticator.LOGIN_ACTION)
                && (authenticator instanceof FormAuthenticator || settings.requestAuthentication() != null);
    }

    /**
     * Whether {@code req} is a login posted from another site, which the login action refuses before its credentials
     * are read and before it creates or changes a session (BUG-20261219-52): see {@link LoginOrigin}. A refusal is
     * logged at WARNING, once a minute, with the request's values escaped and cut; the others at DEBUG.
     */
    private boolean refusesLoginFromAnotherSite(HttpServletRequestImpl req, String canonicalPath) {
        if (!loginOriginCheck || !"POST".equals(req.getMethod()) || !answersLoginAction(canonicalPath)) return false;
        String fetchSite = req.getHeader("Sec-Fetch-Site");
        String origin = req.getHeader("Origin");
        if (!LoginOrigin.refuses(fetchSite, origin, req.getScheme(), req.getServerName(), req.getServerPort())) {
            return false;
        }
        refusedLogins.log(LOG, "login-origin", () -> refusedLoginMessage(req, fetchSite, origin));
        // The form is not read: its user name stays unknown.
        SecurityAudit.loginFailed(req, HttpServletRequest.FORM_AUTH, null, CROSS_SITE);
        return true;
    }

    /** The log line of a login {@link #refusesLoginFromAnotherSite} refused; its request values quoted. */
    private static String refusedLoginMessage(HttpServletRequestImpl req, String fetchSite, String origin) {
        String scheme = req.getScheme();
        String host = req.getServerName();
        int port = req.getServerPort();
        String hint = LoginOrigin.onlySchemeDiffers(origin, scheme, host, port)
                ? "; the Origin's scheme differs from the request's: a TLS-terminating proxy must be declared trusted,"
                        + " or set vidocq.servlet.form-login-origin-check=false"
                : "";
        return "refused a login posted to j_security_check of context '" + req.getContextPath()
                + "' from another site (Sec-Fetch-Site " + LoginOrigin.quoted(fetchSite) + ", Origin "
                + LoginOrigin.quoted(origin) + ", server " + LoginOrigin.quoted(scheme + "://" + host + ":" + port)
                + ")" + hint + "; " + LoginOrigin.CHECK_PARAMETER + "=false turns this check off";
    }

    /**
     * Applies the constraint of {@code canonicalPath} and the request method. Returns {@code true}
     * when the request proceeds; otherwise the response is produced (401 challenge, 403, or the
     * mechanism's challenge) and {@code false} is returned. Any exception fails closed: the caller
     * does not invoke the target. Order: the identity cached in the session (FORM) is restored, a
     * CONFIDENTIAL constraint on a plain request is refused or redirected to HTTPS, a login posted from another site is
     * refused, then a FORM login action is handled
     * (whatever its access rule), then the access rule applies.
     */
    public boolean admit(HttpServletRequestImpl req, HttpServletResponse res, String canonicalPath)
            throws IOException, ServletException {
        if (refuseAll) {
            if (warned.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING,
                        "Context ''{0}'' has no security configured (it was not built by the deployer and no "
                                + "WebSecurity was set): every request is refused with 403",
                        req.getContextPath());
            }
            res.sendError(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        restoreIdentity(req);
        Decision decision = constraints.decide(canonicalPath, req.getMethod());
        // The transport guarantee comes first, the login action included: a confidential
        // application never accepts credentials over plain HTTP.
        if (decision.confidential() && !req.isSecure()) {
            refuseInsecure(req, res);
            return false;
        }
        if (refusesLoginFromAnotherSite(req, canonicalPath)) {
            res.sendError(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        if (authenticator instanceof FormAuthenticator form && form.isLoginAction(canonicalPath)) {
            form.processLogin(req, res, this);
            return false;
        }
        RequestAuthentication hook = settings.requestAuthentication();
        if (hook != null) {
            return admitThroughHook(hook, req, res, decision, canonicalPath);
        }
        if (settings.accessControl() != null) {
            return admitByAccessControl(req, res, canonicalPath, decision);
        }
        switch (decision.access()) {
            case UNCHECKED -> { return true; }
            case EXCLUDED -> { return deny(req, res, EXCLUDED_RESOURCE); }
            case ROLES -> {
                // Authenticated access: the identity and its roles are checked below.
            }
        }
        if (req.identity() == null) {
            authenticator.authenticate(req).ifPresent(id -> req.bindIdentity(id, authenticator.authType()));
        }
        if (req.identity() == null) {
            authenticator.challenge(req, res);
            return false;
        }
        if (!decision.permits(req.identity())) {
            return deny(req, res, ROLE);
        }
        return true;
    }

    /** Answers 403 and writes the denial, and why, on the security audit log; always {@code false}. */
    private static boolean deny(HttpServletRequestImpl req, HttpServletResponse res, String reason) throws IOException {
        SecurityAudit.accessDenied(req, reason);
        res.sendError(HttpServletResponse.SC_FORBIDDEN);
        return false;
    }

    /**
     * The access rule once a {@link RequestAuthentication} took over: it is asked for every request, mandatory
     * when the resource is protected. Whoever it leaves anonymous gets 403 on a protected resource (there is no
     * mechanism of the container to challenge with), and an exception fails closed.
     */
    private boolean admitThroughHook(RequestAuthentication hook, HttpServletRequestImpl req, HttpServletResponse res,
                                     Decision decision, String canonicalPath) throws IOException, ServletException {
        AccessControl control = settings.accessControl();
        if (control == null && decision.access() == Decision.Access.EXCLUDED) {
            return deny(req, res, EXCLUDED_RESOURCE);
        }
        boolean mandatory = decision.access() == Decision.Access.ROLES;
        switch (hook.validateRequest(req, res, mandatory)) {
            case RequestAuthentication.Outcome.ResponseSent _ -> {
                // A login that answers itself (a redirect) leaves its session anonymous until the request ends.
                req.protectSessionHoldingALogin();
                return false;
            }
            case RequestAuthentication.Outcome.Authenticated(var who, var type) -> req.bindIdentity(who, type);
            case RequestAuthentication.Outcome.Anonymous _ -> {
                // Nobody was identified: a protected resource refuses the request below.
            }
        }
        if (control != null) {
            return permitted(control, req, res, canonicalPath);
        }
        if (mandatory && (req.identity() == null || !decision.permits(req.identity()))) {
            return deny(req, res, req.identity() == null ? UNAUTHENTICATED : ROLE);
        }
        return true;
    }

    /**
     * The access rule once an {@link AccessControl} decides, with the container's own mechanism: a caller the
     * policy does not know is challenged when the constraints would have asked for one.
     */
    private boolean admitByAccessControl(HttpServletRequestImpl req, HttpServletResponse res, String canonicalPath,
                                         Decision decision) throws IOException, ServletException {
        if (req.identity() == null && decision.access() == Decision.Access.ROLES) {
            authenticator.authenticate(req).ifPresent(id -> req.bindIdentity(id, authenticator.authType()));
            if (req.identity() == null && !settings.accessControl().permits(canonicalPath, req.getMethod(), null,
                    ConstraintTable.constraintsOf(constraints))) {
                authenticator.challenge(req, res);
                return false;
            }
        }
        return permitted(settings.accessControl(), req, res, canonicalPath);
    }

    /** Asks the {@link AccessControl}; a refusal is 403 and an exception fails closed (the caller reports 500). */
    private boolean permitted(AccessControl control, HttpServletRequestImpl req, HttpServletResponse res,
                              String canonicalPath) throws IOException {
        if (control.permits(canonicalPath, req.getMethod(), req.identity(), ConstraintTable.constraintsOf(constraints))) {
            return true;
        }
        return deny(req, res, POLICY);
    }

    /**
     * A CONFIDENTIAL/INTEGRAL constraint on a plain request (section 13.8). With an HTTPS port, configured
     * or answered by the port source at this request, the client is redirected to the same URI over HTTPS, whatever the method (a request
     * body is not carried over). The redirect host is the client's {@code Host} header when it is a
     * plain host name (letters, digits, dots, hyphens): the client can only redirect itself. Without
     * an HTTPS port, or when the Host is malformed, an IPv6 literal or carries userinfo, or the raw
     * URI or query holds a space, control or non-ASCII character, the request is refused with 403.
     */
    private void refuseInsecure(HttpServletRequestImpl req, HttpServletResponse res) throws IOException {
        int port = settings.redirectPort();
        String host = req.getServerName();
        String uri = req.getRequestURI();
        String query = req.getQueryString();
        // The path must start with '/', or "https://host:port" + "@evil/x" would make the host userinfo.
        if (port < 0 || !isPlainHost(host) || uri == null || !uri.startsWith("/")
                || !isPrintable(uri) || (query != null && !isPrintable(query))) {
            deny(req, res, INSECURE_TRANSPORT);
            return;
        }
        res.sendRedirect("https://" + host + (port == 443 ? "" : ":" + port) + uri
                + (query == null ? "" : "?" + query));
    }

    /** No space, control character or non-ASCII character: the raw URI is copied into a header as is. */
    private static boolean isPrintable(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return false;
        }
        return true;
    }

    /**
     * Letters, digits, {@code '.'} and {@code '-'} only, at most 253 characters: no userinfo, path,
     * port, bracketed IPv6 literal, space or CR/LF can reach a {@code Location} header.
     */
    static boolean isPlainHost(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** A session-based identity (section 13.7), cached by {@link #loggedIn}. */
    record CachedIdentity(Identity identity, String authType) implements java.io.Serializable {}

    /**
     * Binds the identity cached in the session, if any, to a request that has none yet. The
     * session is read without handing it out to the request, so a request on an id that a later
     * login changes stops reaching the session (BUG-20261206-106).
     */
    void restoreIdentity(HttpServletRequestImpl req) {
        if (!authenticator.sessionBased() || req.identity() != null) return;
        HttpSessionImpl s = req.sessionForContainer();
        if (s != null
                && s.note(FormAuthenticator.IDENTITY_NOTE) instanceof CachedIdentity(var identity, var authType)) {
            req.bindIdentity(identity, authType);
        }
    }

    /**
     * A successful login (FORM action or {@code HttpServletRequest.login}). It binds the identity
     * to the request and changes the id of an existing session (session fixation;
     * {@link SecuritySettings#rotateSessionIdOnLogin}). For a session-based mechanism, it then
     * caches the identity in the session, creating one if needed. A session that held the login of another caller
     * is logged out of it first, so that what followed that login (the WebSockets it authenticated) ends with it.
     */
    public void loggedIn(HttpServletRequestImpl req, Identity identity, String authType) {
        endLoginOfAnotherCaller(req.sessionForContainer(), identity);
        req.bindIdentity(identity, authType);
        if (req.getSession(false) != null && settings.rotateSessionIdOnLogin()) req.changeSessionId();
        if (authenticator.sessionBased()) {
            ((HttpSessionImpl) req.getSession(true))
                    .setNote(FormAuthenticator.IDENTITY_NOTE, new CachedIdentity(identity, authType));
        }
    }

    /**
     * {@code HttpServletRequest.logout}: the request's and the session's identity are cleared, and so is the mark
     * that keeps a logged-in session at the live session limit; the session stays. When the runtime's
     * {@code cleanSubject} throws, the identity and the login are cleared all the same, then the failure propagates.
     */
    public void loggedOut(HttpServletRequestImpl req) {
        RequestAuthentication hook = settings.requestAuthentication();
        String who = req.getRemoteUser();
        String mechanism = req.getAuthType();
        var failures = new ListenerFailures();
        if (hook != null) failures.call(() -> hook.cleanSubject(req));
        req.bindIdentity(null, null);
        if (req.getSession(false) instanceof HttpSessionImpl s) {
            failures.call(s::forgetLogin);
        }
        if (who != null) SecurityAudit.loggedOut(req, mechanism, who);
        failures.rethrow();
    }

    /**
     * {@code session} holds the container login of a caller other than {@code next}'s: it is logged out of it
     * ({@link HttpSessionImpl#forgetLogin()}), which ends what followed it. A login again as the same caller keeps it.
     */
    private static void endLoginOfAnotherCaller(HttpSessionImpl session, Identity next) {
        if (session != null
                && session.note(FormAuthenticator.IDENTITY_NOTE) instanceof CachedIdentity(var previous, _)
                && !previous.name().equals(next.name())) {
            session.forgetLogin();
        }
    }
}
