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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.http.TooManyParametersException;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Parameters seen by the target of a forward or an include (Servlet 6.1 section 9.1.1): the
 * parameters of the dispatch query string come first, followed by the original values of the
 * same name; the other original parameters are unchanged. The original request keeps its own
 * parameters, so they revert once the dispatch returns.
 */
final class DispatchParameters {

    private DispatchParameters() {}

    /**
     * Merges the dispatch query string into the caller's parameters, the query's values first. The
     * dispatch query string is counted on its own against {@code maxParameterCount}, as the query
     * string of a request is (BUG-20261206-108): one the request refused, over the limit alone, is
     * refused again, while the client's own query string carried by a zero-argument
     * {@code AsyncContext.dispatch()} or a forward to {@code "?" + getQueryString()} is not counted twice.
     * The merged view thus holds at most twice the limit.
     *
     * @param original          the caller's parameters (query string and form body), already bounded
     * @param queryString       the dispatch query string, may be {@code null}
     * @param maxParameterCount the request's {@link RequestLimits#maxParameterCount()}, {@code -1} for none
     * @return an unmodifiable merged view; {@code original} itself when the query adds nothing
     * @throws TooManyParametersException when the dispatch query string alone goes over the limit
     */
    static Map<String, String[]> merge(Map<String, String[]> original, String queryString, Charset charset,
                                       int maxParameterCount) {
        if (queryString == null || queryString.isEmpty()) return original;
        var query = new LinkedHashMap<String, List<String>>();
        HttpServletRequestImpl.decodeInto(query, queryString, charset,
                new HttpServletRequestImpl.ParameterCount(maxParameterCount, 0));
        if (query.isEmpty()) return original;
        var out = new LinkedHashMap<String, String[]>();
        for (var e : query.entrySet()) {
            List<String> values = new ArrayList<>(e.getValue());
            String[] previous = original.get(e.getKey());
            if (previous != null) values.addAll(Arrays.asList(previous));
            out.put(e.getKey(), values.toArray(new String[0]));
        }
        for (var e : original.entrySet()) out.putIfAbsent(e.getKey(), e.getValue().clone());
        return Collections.unmodifiableMap(out);
    }

    /**
     * The {@link RequestLimits#maxParameterCount()} of the container request under {@code request} and
     * its wrappers; when the chain does not end on one, that of the context {@code request} names, else
     * the default.
     */
    static int maxParameterCount(ServletRequest request) {
        ServletRequest r = request;
        for (int depth = 0; r != null && depth < 64; depth++) {
            if (r instanceof HttpServletRequestImpl impl) return impl.maxParameterCount();
            r = r instanceof ServletRequestWrapper w ? w.getRequest() : null;
        }
        ServletContext context;
        try {
            context = request == null ? null : request.getServletContext();
        } catch (RuntimeException _) {
            context = null; // an application request object that has no context
        }
        return context instanceof VidocqServletContext vidocq ? vidocq.requestLimits().maxParameterCount()
                : RequestLimits.DEFAULTS.maxParameterCount();
    }

    /**
     * The merged parameters of one dispatch, computed on first use and only once. When the dispatch
     * query string goes over the parameter limit, the first call throws, as on the request itself, and
     * the target sees the caller's parameters alone from then on.
     */
    static final class View {
        private final ServletRequest request;
        private final Supplier<Map<String, String[]>> original;
        private final String queryString;
        private final Charset charset;
        private Map<String, String[]> merged;

        /**
         * @param request  the request the dispatch wraps: its container request gives the parameter limit
         * @param original the caller's parameters
         */
        View(ServletRequest request, Supplier<Map<String, String[]>> original, String queryString, Charset charset) {
            this.request = request;
            this.original = original;
            this.queryString = queryString;
            this.charset = charset;
        }

        Map<String, String[]> map() {
            Map<String, String[]> m = merged;
            if (m != null) return m;
            // A refusal of the caller's own parameters propagates without caching anything here.
            Map<String, String[]> callers = original.get();
            try {
                m = merge(callers, queryString, charset, maxParameterCount(request));
            } catch (TooManyParametersException e) {
                merged = callers;
                throw e;
            }
            merged = m;
            return m;
        }

        String first(String name) {
            String[] v = map().get(name);
            return v == null || v.length == 0 ? null : v[0];
        }

        String[] values(String name) {
            String[] v = map().get(name);
            return v == null ? null : v.clone();
        }

        java.util.Enumeration<String> names() {
            return Collections.enumeration(map().keySet());
        }
    }

    /**
     * Section 9.1: the dispatcher of the relative {@code path}, resolved against the current request
     * path ({@code servletPath + pathInfo}). That request path is decoded (section 3.5.2), so it may
     * hold a {@code '?'} the client sent as {@code %3F}: it is a character of its segment, and only
     * the {@code '?'} of {@code path} itself starts the dispatch query. Joined into one string, the
     * client's {@code '?'} would cut the dispatch path where the client chose and the dispatch could
     * land on a resource a security constraint protects (BUG-20261204-12). While the parent path holds
     * no {@code '?'}, the joined path goes through {@code absolute} as before; otherwise the
     * {@code context} resolves the path and the query apart, and a foreign context gives no dispatcher.
     */
    static RequestDispatcher relativeDispatcher(String servletPath, String pathInfo, String path,
                                                ServletContext context,
                                                Function<String, RequestDispatcher> absolute) {
        String current = (servletPath == null ? "" : servletPath) + (pathInfo == null ? "" : pathInfo);
        int slash = current.lastIndexOf('/');
        String parent = slash <= 0 ? "/" : current.substring(0, slash + 1);
        if (parent.indexOf('?') < 0) return absolute.apply(parent + path);
        if (!(context instanceof VidocqServletContext vidocq)) return null;
        int q = path.indexOf('?');
        return q < 0 ? vidocq.requestDispatcher(parent + path, null)
                : vidocq.requestDispatcher(parent + path.substring(0, q), path.substring(q + 1));
    }
}
