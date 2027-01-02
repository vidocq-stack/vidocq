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

import io.vidocq.jakartaee.foy.internal.dispatcher.UrlPatternMatcher;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Finds the security constraints that a Jakarta REST servlet leaves open on a path with a trailing slash.
 *
 * <p>A Jakarta REST application matches a path whether it ends with a slash or not (Jakarta REST 4.0 section 3.7.2), and
 * a servlet container does not: a constraint on an exact pattern ({@code /api/admin/list}) or an extension pattern
 * ({@code *.json}) does not match {@code /api/admin/list/}, which the REST servlet serves as the same resource (Servlet
 * 6.1 section 12.2). A prefix pattern matches both.
 *
 * <p>A REST servlet is known by the names Jakarta REST 4.0 section 2.3.2 gives a servlet deployment: the init
 * parameter {@value #APPLICATION_PARAMETER}, or the servlet name {@value #APPLICATION_SERVLET_NAME}. No REST
 * implementation is named here.
 */
public final class RestServletConstraints {

    /** The init parameter of a servlet that serves a Jakarta REST application (Jakarta REST 4.0 section 2.3.2). */
    public static final String APPLICATION_PARAMETER = "jakarta.ws.rs.Application";

    /** The servlet name a Jakarta REST servlet may take (Jakarta REST 4.0 section 2.3.2). */
    public static final String APPLICATION_SERVLET_NAME = "jakarta.ws.rs.core.Application";

    private RestServletConstraints() {}

    /** Whether the servlet serves a Jakarta REST application. */
    public static boolean isRestServlet(String servletName, Map<String, String> initParams) {
        return APPLICATION_SERVLET_NAME.equals(servletName) || initParams.containsKey(APPLICATION_PARAMETER);
    }

    /**
     * One line for each exact or extension pattern of {@code constrainedPatterns} that falls under a prefix (or the
     * root) mapping of the REST servlet, for a deploy-time WARNING.
     *
     * @param constrainedPatterns the url-patterns that carry a security constraint
     * @param servletName         the name of the REST servlet
     * @param servletMappings     its url-patterns
     */
    public static List<String> trailingSlashWarnings(Collection<String> constrainedPatterns, String servletName,
                                                     Collection<String> servletMappings) {
        List<String> out = new ArrayList<>();
        for (String mapping : servletMappings) {
            UrlPatternMatcher servlet = UrlPatternMatcher.of(mapping);
            if (servlet.kind() != UrlPatternMatcher.Kind.PREFIX && servlet.kind() != UrlPatternMatcher.Kind.DEFAULT) {
                // An exact or an extension mapping is not reached with a trailing slash at all.
                continue;
            }
            for (String pattern : constrainedPatterns) {
                UrlPatternMatcher constraint = UrlPatternMatcher.of(pattern);
                boolean exact = constraint.kind() == UrlPatternMatcher.Kind.EXACT;
                // An exact pattern the mapping reaches, or any extension pattern: both miss the path with a trailing slash
                if ((exact && servlet.matches(pattern)) || constraint.kind() == UrlPatternMatcher.Kind.EXTENSION) {
                    out.add(message(pattern, exact, servletName, mapping));
                }
            }
        }
        return out;
    }

    private static String message(String pattern, boolean exact, String servletName, String mapping) {
        String example = exact ? pattern + "/" : "a path that ends with " + pattern.substring(1) + "/";
        String hint = exact ? "'" + pattern + "/*'" : "'" + mapping + "'";
        return "The security constraint on url-pattern '" + pattern + "' falls under the mapping '" + mapping
                + "' of the Jakarta REST servlet '" + servletName + "', and does not cover the same path with a"
                + " trailing slash (" + example + "): Jakarta REST still matches it to the same resource, and the"
                + " request is not constrained. Use a prefix url-pattern (" + hint + " for instance) or @RolesAllowed on the resource";
    }
}
