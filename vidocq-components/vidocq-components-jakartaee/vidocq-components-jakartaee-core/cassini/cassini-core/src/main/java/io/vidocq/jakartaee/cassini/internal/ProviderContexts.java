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

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.core.Variant;

import java.io.InputStream;
import java.net.URI;
import java.security.Principal;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Jakarta REST 4.0 §9.1: the {@code @Context} values of an object that concurrent requests share: a provider, or a
 * resource that lives longer than one request (an {@code Application.getSingletons()} instance, a CDI bean of a scope
 * wider than the request, §3.1.1). A value injected into one of its fields must resolve the request being processed
 * when it is used, not the request that ran the injection. Each value here is one object for the whole application:
 * every call looks up the current request in {@link RequestScope} and delegates to the value
 * {@link FieldInjector#resolveContext} builds for it, so a request that runs between the injection and the read can no
 * longer hand its own values to another (vidocq-security-scans#122, scan findings {@code 20261203-F8}, {@code F9},
 * {@code F10} and {@code F16}). Outside a request, a call fails rather than answer for another request.
 */
public final class ProviderContexts {

    private ProviderContexts() {
    }

    /** What shares the values, which decides the request state they answer for. */
    public enum Holder {
        /** A provider: the match and the request it was injected for last ({@code Invoker.injectProviderContexts}),
         *  with no resource method when none is matched (§6.7.1). */
        PROVIDER("a provider"),
        /** A shared resource: the match and the request of the resource method being processed. */
        RESOURCE("a shared resource");

        private final String description;

        Holder(String description) {
            this.description = description;
        }
    }

    /** What a provider's fields are resolved against when no resource method is matched (§6.7.1). */
    private static final MatchResult UNMATCHED = new MatchResult(null, Map.of());

    private static final Map<Class<?>, Object> PROVIDER_VALUES = values(Holder.PROVIDER);
    private static final Map<Class<?>, Object> RESOURCE_VALUES = values(Holder.RESOURCE);

    private static Map<Class<?>, Object> values(Holder holder) {
        return Map.of(
                ResourceInfo.class, FieldInjector.currentResourceInfo(holder),
                HttpHeaders.class, new CurrentHttpHeaders(holder),
                UriInfo.class, new CurrentUriInfo(holder),
                Request.class, new CurrentRequest(holder),
                SecurityContext.class, new CurrentSecurityContext(holder),
                ResourceContext.class, new CurrentResourceContext(holder),
                ContainerRequestContext.class, new CurrentContainerRequestContext(holder));
    }

    /**
     * The value of a {@code @Context} field of type {@code type} in a provider: the shared object that resolves the
     * current request for a type whose value depends on it, else the value {@link FieldInjector#resolveContext}
     * gives, which the request does not change ({@code Providers}, {@code Application}, {@code Configuration}).
     */
    public static Object forProvider(Class<?> type, MatchResult match, CassiniHttpExchange request) {
        return forHolder(Holder.PROVIDER, type, match, request);
    }

    /** As {@link #forProvider}, for what {@code holder} names: a provider, or a resource that requests share. */
    public static Object forHolder(Holder holder, Class<?> type, MatchResult match, CassiniHttpExchange request) {
        Object shared = (holder == Holder.PROVIDER ? PROVIDER_VALUES : RESOURCE_VALUES).get(type);
        return shared != null ? shared : FieldInjector.resolveContext(type, match, request);
    }

    /** The value of {@code type} for the request being processed, as {@code holder} sees it ({@link Holder}). */
    static <T> T current(Class<T> type, Holder holder) {
        RequestScope scope = RequestScope.current();
        if (scope != null && holder == Holder.PROVIDER && scope.providerRequest != null) {
            return resolve(type, scope.providerMatch, scope.providerRequest);
        }
        if (scope == null || scope.request == null) {
            throw new IllegalStateException("A @Context " + type.getSimpleName() + " of " + holder.description
                    + " is used while no request is processed (Jakarta REST 4.0 §9.1)");
        }
        return resolve(type, scope.match, scope.request);
    }

    private static <T> T resolve(Class<T> type, MatchResult match, CassiniHttpExchange request) {
        return type.cast(FieldInjector.resolveContext(type, match == null ? UNMATCHED : match, request));
    }

    private static final class CurrentHttpHeaders implements HttpHeaders {
        private final Holder holder;
        CurrentHttpHeaders(Holder holder) { this.holder = holder; }
        private HttpHeaders headers() { return current(HttpHeaders.class, holder); }
        @Override public List<String> getRequestHeader(String name) { return headers().getRequestHeader(name); }
        @Override public String getHeaderString(String name) { return headers().getHeaderString(name); }
        @Override public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate) {
            return headers().containsHeaderString(name, valueSeparatorRegex, valuePredicate);
        }
        @Override public boolean containsHeaderString(String name, Predicate<String> valuePredicate) {
            return headers().containsHeaderString(name, valuePredicate);
        }
        @Override public MultivaluedMap<String, String> getRequestHeaders() { return headers().getRequestHeaders(); }
        @Override public List<MediaType> getAcceptableMediaTypes() { return headers().getAcceptableMediaTypes(); }
        @Override public List<Locale> getAcceptableLanguages() { return headers().getAcceptableLanguages(); }
        @Override public MediaType getMediaType() { return headers().getMediaType(); }
        @Override public Locale getLanguage() { return headers().getLanguage(); }
        @Override public Map<String, Cookie> getCookies() { return headers().getCookies(); }
        @Override public Date getDate() { return headers().getDate(); }
        @Override public int getLength() { return headers().getLength(); }
    }

    private static final class CurrentUriInfo implements UriInfo {
        private final Holder holder;
        CurrentUriInfo(Holder holder) { this.holder = holder; }
        private UriInfo uriInfo() { return current(UriInfo.class, holder); }
        @Override public String getPath() { return uriInfo().getPath(); }
        @Override public String getPath(boolean decode) { return uriInfo().getPath(decode); }
        @Override public List<PathSegment> getPathSegments() { return uriInfo().getPathSegments(); }
        @Override public List<PathSegment> getPathSegments(boolean decode) { return uriInfo().getPathSegments(decode); }
        @Override public URI getRequestUri() { return uriInfo().getRequestUri(); }
        @Override public UriBuilder getRequestUriBuilder() { return uriInfo().getRequestUriBuilder(); }
        @Override public URI getAbsolutePath() { return uriInfo().getAbsolutePath(); }
        @Override public UriBuilder getAbsolutePathBuilder() { return uriInfo().getAbsolutePathBuilder(); }
        @Override public URI getBaseUri() { return uriInfo().getBaseUri(); }
        @Override public UriBuilder getBaseUriBuilder() { return uriInfo().getBaseUriBuilder(); }
        @Override public MultivaluedMap<String, String> getPathParameters() { return uriInfo().getPathParameters(); }
        @Override public MultivaluedMap<String, String> getPathParameters(boolean decode) { return uriInfo().getPathParameters(decode); }
        @Override public MultivaluedMap<String, String> getQueryParameters() { return uriInfo().getQueryParameters(); }
        @Override public MultivaluedMap<String, String> getQueryParameters(boolean decode) { return uriInfo().getQueryParameters(decode); }
        @Override public List<String> getMatchedURIs() { return uriInfo().getMatchedURIs(); }
        @Override public String getMatchedResourceTemplate() { return uriInfo().getMatchedResourceTemplate(); }
        @Override public List<String> getMatchedURIs(boolean decode) { return uriInfo().getMatchedURIs(decode); }
        @Override public List<Object> getMatchedResources() { return uriInfo().getMatchedResources(); }
        @Override public URI resolve(URI uri) { return uriInfo().resolve(uri); }
        @Override public URI relativize(URI uri) { return uriInfo().relativize(uri); }
    }

    private static final class CurrentRequest implements Request {
        private final Holder holder;
        CurrentRequest(Holder holder) { this.holder = holder; }
        private Request request() { return current(Request.class, holder); }
        @Override public String getMethod() { return request().getMethod(); }
        @Override public Variant selectVariant(List<Variant> variants) { return request().selectVariant(variants); }
        @Override public Response.ResponseBuilder evaluatePreconditions(EntityTag eTag) { return request().evaluatePreconditions(eTag); }
        @Override public Response.ResponseBuilder evaluatePreconditions(Date lastModified) { return request().evaluatePreconditions(lastModified); }
        @Override public Response.ResponseBuilder evaluatePreconditions(Date lastModified, EntityTag eTag) {
            return request().evaluatePreconditions(lastModified, eTag);
        }
        @Override public Response.ResponseBuilder evaluatePreconditions() { return request().evaluatePreconditions(); }
    }

    private static final class CurrentSecurityContext implements SecurityContext {
        private final Holder holder;
        CurrentSecurityContext(Holder holder) { this.holder = holder; }
        private SecurityContext securityContext() { return current(SecurityContext.class, holder); }
        @Override public Principal getUserPrincipal() { return securityContext().getUserPrincipal(); }
        @Override public boolean isUserInRole(String role) { return securityContext().isUserInRole(role); }
        @Override public boolean isSecure() { return securityContext().isSecure(); }
        @Override public String getAuthenticationScheme() { return securityContext().getAuthenticationScheme(); }
    }

    private static final class CurrentResourceContext implements ResourceContext {
        private final Holder holder;
        CurrentResourceContext(Holder holder) { this.holder = holder; }
        @Override public <T> T getResource(Class<T> resourceClass) { return current(ResourceContext.class, holder).getResource(resourceClass); }
        @Override public <T> T initResource(T resource) { return current(ResourceContext.class, holder).initResource(resource); }
    }

    /**
     * What a {@code ContainerRequestContext} field of a shared object reads: the request being processed, as every
     * call looks it up. Jakarta REST defines no such injection, so the request it reads is what it offers: a call
     * that would change the request refuses, since the context it would change is built for the call and then lost.
     * A filter changes the request through the context it is given.
     */
    private static final class CurrentContainerRequestContext implements ContainerRequestContext {
        private final Holder holder;
        CurrentContainerRequestContext(Holder holder) { this.holder = holder; }
        private ContainerRequestContext request() { return current(ContainerRequestContext.class, holder); }
        private static UnsupportedOperationException refused(String call) {
            return new UnsupportedOperationException(call + " is not available on the ContainerRequestContext injected"
                    + " into a field of a shared object: use the context the filter is given");
        }
        @Override public Object getProperty(String name) { return request().getProperty(name); }
        @Override public java.util.Collection<String> getPropertyNames() { return request().getPropertyNames(); }
        @Override public void setProperty(String name, Object object) { request().setProperty(name, object); }
        @Override public void removeProperty(String name) { request().removeProperty(name); }
        @Override public UriInfo getUriInfo() { return request().getUriInfo(); }
        @Override public void setRequestUri(URI requestUri) { throw refused("setRequestUri"); }
        @Override public void setRequestUri(URI baseUri, URI requestUri) { throw refused("setRequestUri"); }
        @Override public Request getRequest() { return request().getRequest(); }
        @Override public String getMethod() { return request().getMethod(); }
        @Override public void setMethod(String method) { throw refused("setMethod"); }
        @Override public MultivaluedMap<String, String> getHeaders() { return request().getHeaders(); }
        @Override public String getHeaderString(String name) { return request().getHeaderString(name); }
        @Override public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate) {
            return request().containsHeaderString(name, valueSeparatorRegex, valuePredicate);
        }
        @Override public boolean containsHeaderString(String name, Predicate<String> valuePredicate) {
            return request().containsHeaderString(name, valuePredicate);
        }
        @Override public Date getDate() { return request().getDate(); }
        @Override public Locale getLanguage() { return request().getLanguage(); }
        @Override public int getLength() { return request().getLength(); }
        @Override public MediaType getMediaType() { return request().getMediaType(); }
        @Override public List<MediaType> getAcceptableMediaTypes() { return request().getAcceptableMediaTypes(); }
        @Override public List<Locale> getAcceptableLanguages() { return request().getAcceptableLanguages(); }
        @Override public Map<String, Cookie> getCookies() { return request().getCookies(); }
        @Override public boolean hasEntity() { return request().hasEntity(); }
        @Override public InputStream getEntityStream() { return request().getEntityStream(); }
        @Override public void setEntityStream(InputStream input) { throw refused("setEntityStream"); }
        @Override public SecurityContext getSecurityContext() { return request().getSecurityContext(); }
        @Override public void setSecurityContext(SecurityContext context) { throw refused("setSecurityContext"); }
        @Override public void abortWith(Response response) { throw refused("abortWith"); }
    }
}
