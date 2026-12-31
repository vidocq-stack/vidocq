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
package io.vidocq.microprofile.cervantes.jaxrs;

import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import io.vidocq.microprofile.cervantes.api.JwtValidator;
import io.vidocq.microprofile.cervantes.cdi.JsonWebTokenContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MicroProfile JWT authentication filter: extracts the bearer token from:
 * <ol>
 *   <li>the {@code Authorization: Bearer …} header (default behaviour);</li>
 *   <li>a cookie named by {@code mp.jwt.token.cookie} when {@code mp.jwt.token.header=Cookie}.</li>
 * </ol>
 *
 * <p>{@code @PreMatching}, so that the token is checked and the security context set before the
 * request is matched, ahead of every post-matching filter whatever its priority, and priority
 * {@link Priorities#AUTHENTICATION} among the pre-matching filters. ({@code setSecurityContext}
 * itself may be called from any request filter: {@code ContainerRequestContext} only forbids it
 * in a response filter.) A validation failure aborts the request with {@code 401} and the
 * {@code WWW-Authenticate} header of RFC 6750. When no token is present the request remains anonymous
 * — authorization ({@code @RolesAllowed}, etc.) will decide.</p>
 *
 * <p>The reason of a refusal is logged at {@code DEBUG}: anyone who reaches the server can have a token
 * refused, and a client whose token has just expired does it in normal operation, so a level that is on by
 * default would let the clients decide how large the log is. The line holds neither the token nor a claim. The
 * one thing only the operator can mend, tokens ignored for want of a verification key, is a {@code WARNING},
 * once.</p>
 *
 * <p>Each token accepted or refused is also one line of the security audit log ({@link SecurityAudit}, logger
 * {@code io.vidocq.security.audit}): INFO with the caller's name, WARNING with a reason code and nothing of the token.
 * That logger is the application's to route, to filter or to turn off.</p>
 *
 * <p>Also sets the token on the {@link JsonWebTokenContext} (request scope) to make the
 * principal injectable via CDI ({@code @Inject JsonWebToken}).</p>
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION)
@ApplicationScoped
public class JwtAuthenticationFilter implements ContainerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    /** MP JWT spec §9.2.3: default token header name. */
    private static final String DEFAULT_TOKEN_HEADER = "Authorization";

    private static final System.Logger LOG = System.getLogger(JwtAuthenticationFilter.class.getName());
    /** How much of a validator's message one line of the log holds. */
    private static final int MAX_REASON_LENGTH = 200;

    private final AtomicBoolean ignoredTokenReported = new AtomicBoolean();
    private JwtValidator validator;
    private JsonWebTokenContext tokenContext;

    public JwtAuthenticationFilter() {
        // required by CDI to proxy a normal-scoped bean; the injection constructor sets the fields
    }

    @Inject
    JwtAuthenticationFilter(JwtValidator validator, JsonWebTokenContext tokenContext) {
        this.validator = validator;
        this.tokenContext = tokenContext;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String rawToken = extractToken(requestContext);
        if (rawToken == null) {
            return; // no token → leave the request anonymous
        }
        if (validator == null) {
            // MP-JWT not configured (no JwtValidator) → leave the request anonymous. Without this
            // guard, an app that ships cervantes but configures no mp.jwt.verify.* (e.g. a second,
            // non-OIDC Bearer issuer) would NPE on every Bearer.
            warnThatTokensAreIgnored();
            return;
        }
        try {
            JsonWebToken jwt = validator.validate(rawToken);
            tokenContext.setToken(jwt);
            SecurityContext previous = requestContext.getSecurityContext();
            boolean secure = previous != null && previous.isSecure();
            requestContext.setSecurityContext(new JwtSecurityContext(jwt, secure));
            SecurityAudit.tokenAccepted(requestContext, jwt.getName());
        } catch (JwtValidationException e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "Bearer token refused: " + reason(e, rawToken));
            SecurityAudit.tokenRefused(requestContext, e.getMessage());
            requestContext.abortWith(BearerChallenge.invalidToken());
        }
    }

    /** Once per filter: whoever may send a request may send a million of them. */
    private void warnThatTokensAreIgnored() {
        if (ignoredTokenReported.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING, "A bearer token was received and ignored, and so is every other one: no"
                    + " verification key is configured, so callers stay anonymous. Set mp.jwt.verify.publickey or"
                    + " mp.jwt.verify.publickey.location to authenticate them.");
        }
    }

    /**
     * Why a token was refused, on one line of bounded length and without the token: the message of a validator may
     * quote what the client sent, and its cause too, which is why the cause is not logged.
     */
    private static String reason(JwtValidationException refusal, String rawToken) {
        String message = String.valueOf(refusal.getMessage());
        if (!rawToken.isEmpty()) {
            message = message.replace(rawToken, "<token>");
        }
        StringBuilder reason = new StringBuilder();
        message.codePoints().limit(MAX_REASON_LENGTH)
                .forEach(c -> reason.appendCodePoint(Character.isISOControl(c) ? ' ' : c));
        return reason.toString();
    }

    /**
     * Extracts the raw token from the request.
     * MP JWT spec §9.2.3:
     * - {@code mp.jwt.token.header=Authorization} (default) → {@code Authorization: Bearer <token>}
     * - {@code mp.jwt.token.header=Cookie} → cookie named by {@code mp.jwt.token.cookie} (default "Bearer")
     * Returns {@code null} if no token is present (anonymous request).
     */
    private static String extractToken(ContainerRequestContext requestContext) {
        String tokenHeader = DEFAULT_TOKEN_HEADER;
        String cookieName = "Bearer";
        try {
            var cfg = ConfigProvider.getConfig();
            tokenHeader = cfg.getOptionalValue("mp.jwt.token.header", String.class).orElse(DEFAULT_TOKEN_HEADER);
            cookieName = cfg.getOptionalValue("mp.jwt.token.cookie", String.class).orElse("Bearer");
        } catch (Exception _) {
            // Config not available during test doubles — fall through to default
        }

        if ("Cookie".equalsIgnoreCase(tokenHeader)) {
            Map<String, Cookie> cookies = requestContext.getCookies();
            if (cookies != null) {
                Cookie cookie = cookies.get(cookieName);
                if (cookie != null) {
                    String value = cookie.getValue();
                    return (value != null && !value.isBlank()) ? value : null;
                }
            }
            return null;
        }

        // Default: Authorization: Bearer <token>
        String authorization = requestContext.getHeaderString(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        return authorization.substring(BEARER_PREFIX.length()).trim();
    }
}
