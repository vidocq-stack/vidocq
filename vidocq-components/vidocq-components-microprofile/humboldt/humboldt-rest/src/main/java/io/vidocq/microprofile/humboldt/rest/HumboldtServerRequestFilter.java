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
package io.vidocq.microprofile.humboldt.rest;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.vidocq.microprofile.humboldt.propagator.w3c.W3CPropagators;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ContainerRequestFilter} that starts a SERVER span for each incoming HTTP
 * request, after extracting any W3C {@code traceparent}.
 *
 * <p>OTel HTTP semantic conventions 1.27+ set on the span:</p>
 * <ul>
 *   <li>{@code http.request.method} — GET/POST/...</li>
 *   <li>{@code http.route} — parameterized template (e.g. {@code /users/{id}}),
 *       rebuilt from the matched resource class and method ({@link ResourceInfo}) and the base path</li>
 *   <li>{@code url.path} — full path including the context root, without query string</li>
 *   <li>{@code url.query} — query string without the leading {@code ?} (if present), credential parameters redacted</li>
 *   <li>{@code url.scheme} — http/https</li>
 *   <li>{@code server.address} — host of the request URI</li>
 *   <li>{@code server.port} — port of the request URI (omitted if it is the scheme default)</li>
 * </ul>
 *
 * <p>Span name: {@code "<METHOD> <route>"} (e.g. {@code "GET /users/{id}"}),
 * in accordance with the OTel HTTP server semconv.</p>
 *
 * <p>The created {@link Span} is stored in the {@link #SPAN_PROPERTY} property of the
 * {@link ContainerRequestContext} for later retrieval by
 * {@link HumboldtServerResponseFilter}. The associated {@link Scope} is stored in
 * {@link #SCOPE_PROPERTY} for symmetrical closing.</p>
 */
@Provider
@jakarta.enterprise.context.Dependent
public class HumboldtServerRequestFilter implements ContainerRequestFilter {

    private static final String HTTP = "http";
    private static final String HTTPS = "https";

    public static final String SPAN_PROPERTY = "io.vidocq.microprofile.humboldt.rest.span";
    public static final String SCOPE_PROPERTY = "io.vidocq.microprofile.humboldt.rest.scope";

    static final AttributeKey<String> HTTP_REQUEST_METHOD = AttributeKey.stringKey("http.request.method");
    static final AttributeKey<String> HTTP_ROUTE = AttributeKey.stringKey("http.route");
    static final AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");
    static final AttributeKey<String> URL_QUERY = AttributeKey.stringKey("url.query");
    static final AttributeKey<String> URL_SCHEME = AttributeKey.stringKey("url.scheme");
    static final AttributeKey<String> SERVER_ADDRESS = AttributeKey.stringKey("server.address");
    static final AttributeKey<Long> SERVER_PORT = AttributeKey.longKey("server.port");

    /**
     * Injected by JAX-RS to retrieve the class and method of the matched resource
     * (post-matching only — this filter is not {@code @PreMatching}).
     * Used to reconstruct {@code http.route} via introspection of {@code @Path} annotations.
     */
    @jakarta.ws.rs.core.Context
    ResourceInfo resourceInfo;

    /**
     * A header received on several lines: {@code getAll} gives every line, as the baggage propagator asks for them.
     * {@code tracestate} is a list too but its propagator asks for one value, which is then the lines joined by
     * commas (RFC 9110, 5.3). Any other header keeps its first line.
     */
    static final TextMapGetter<ContainerRequestContext> HEADER_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(ContainerRequestContext carrier) { // NOSONAR java:S1874 - the API still calls keys() for propagators that list the carrier (Jaeger baggage)
            return carrier.getHeaders().keySet();
        }

        @Override
        public String get(ContainerRequestContext carrier, String key) {
            List<String> values = values(carrier, key);
            if (values.isEmpty()) return null;
            return "tracestate".equals(key) ? String.join(",", values) : values.getFirst();
        }

        @Override
        public Iterator<String> getAll(ContainerRequestContext carrier, String key) {
            return values(carrier, key).iterator();
        }

        private List<String> values(ContainerRequestContext carrier, String key) {
            if (carrier == null) return List.of();
            List<String> values = carrier.getHeaders().get(key);
            return values == null ? List.of() : values;
        }
    };

    @Override
    public void filter(ContainerRequestContext requestContext) {
        // Propagator from the Humboldt global — allows custom propagators declared
        // via SPI ConfigurablePropagatorProvider (MP Telemetry §3.3, cluster D).
        // Falls back to W3CPropagators if GlobalOpenTelemetry is not initialised (unit test
        // without MP Telemetry bootstrap, or tooling that does not configure the runtime).
        OpenTelemetry otel = GlobalOpenTelemetry.get();
        TextMapPropagator propagator = otel.getPropagators().getTextMapPropagator();
        if (isNoop(propagator)) {
            propagator = W3CPropagators.textMap();
        }
        // From the root, not from what the thread holds: a context a request left behind must never become the parent
        // or the baggage of the next request this thread serves.
        Context parent = propagator.extract(Context.root(), requestContext, HEADER_GETTER);

        String method = requestContext.getMethod();
        UriInfo uriInfo = requestContext.getUriInfo();
        URI requestUri = requestUri(uriInfo);
        URI baseUri = uriInfo.getBaseUri();

        // url.path must include the context root (base path) because the OTel HTTP spec expects
        // the full path as seen by the client. Some stacks (including in-process Cassini)
        // return a requestUri stripped of the context — reconstruct from baseUri + getPath().
        String urlPath = buildFullPath(uriInfo);
        URI source = (baseUri != null) ? baseUri : requestUri;
        // null if absent; the values of credential parameters hidden
        String urlQuery = requestUri != null ? UrlRedaction.query(requestUri.getRawQuery()) : null;
        String scheme = httpScheme(source != null ? source.getScheme() : null, requestContext);
        String serverAddress = source != null ? source.getHost() : null;
        int serverPort = source != null ? source.getPort() : -1;
        // The template of the matched resource: a bounded set. Without one the span is named by the path, and the
        // path is not a label of the duration histogram (it is chosen by the client, one series per value).
        String templatedRoute = buildRoute(uriInfo, resourceInfo);
        String route = templatedRoute != null ? templatedRoute : urlPath;
        String spanName = method + " " + route;

        SpanBuilder builder = tracer().spanBuilder(spanName)
                .setSpanKind(SpanKind.SERVER)
                .setParent(parent)
                .setAttribute(HTTP_REQUEST_METHOD, method)
                .setAttribute(URL_PATH, urlPath);
        if (urlQuery != null) builder.setAttribute(URL_QUERY, urlQuery);
        if (scheme != null) builder.setAttribute(URL_SCHEME, scheme);
        if (route != null) builder.setAttribute(HTTP_ROUTE, route);
        if (serverAddress != null) builder.setAttribute(SERVER_ADDRESS, serverAddress);
        if (serverPort > 0 && !isDefaultPortForScheme(serverPort, scheme)) {
            builder.setAttribute(SERVER_PORT, (long) serverPort);
        }

        Span span = builder.startSpan();
        // IMPORTANT: use parent.with(span).makeCurrent() — not span.makeCurrent() —
        // to propagate the baggage extracted from the HTTP header into the current Context.
        // Without this, Baggage.current() in the resource method would return Baggage.empty()
        // even when the client sent a `baggage:` header (see BaggageTest which POSTs to the
        // /baggage endpoint with header baggage=user=naruto and expects the resource to read
        // baggage.getEntryValue("user") == "naruto").
        // Closed by HumboldtServerResponseFilter, which finds it in the request properties.
        @SuppressWarnings("MustBeClosedChecker")
        Scope scope = parent.with(span).makeCurrent();
        requestContext.setProperty(SPAN_PROPERTY, span);
        requestContext.setProperty(SCOPE_PROPERTY, scope);
        // The response filters do not run on every path (a stream, a failure outside the resource method): the end of
        // the request closes the scope and ends the span when they did not.
        Object previous = requestContext.getProperty(REQUEST_COMPLETED_PROPERTY);
        requestContext.setProperty(REQUEST_COMPLETED_PROPERTY, endOfRequest(requestContext, previous));
        requestContext.setProperty(START_NANOS_PROPERTY, System.nanoTime());
        if (templatedRoute != null) requestContext.setProperty(HTTP_ROUTE_PROPERTY, templatedRoute);
        if (scheme != null) requestContext.setProperty(URL_SCHEME_PROPERTY, scheme);
    }

    /**
     * {@code url.scheme} from the scheme of the request URI, in lower case, when it is {@code http} or
     * {@code https}. On a transport that takes the scheme from the request line (absolute-form target) the URI may
     * carry any string, and the scheme is a label of the duration histogram: another value is replaced by what the
     * connection says ({@link jakarta.ws.rs.core.SecurityContext#isSecure()}), and left out when that is unknown.
     */
    private static String httpScheme(String uriScheme, ContainerRequestContext requestContext) {
        if (HTTP.equalsIgnoreCase(uriScheme)) return HTTP;
        if (HTTPS.equalsIgnoreCase(uriScheme)) return HTTPS;
        jakarta.ws.rs.core.SecurityContext security = requestContext.getSecurityContext();
        if (security == null) return null;
        return security.isSecure() ? HTTPS : HTTP;
    }

    /**
     * The request URI, or {@code null} when the request target is no URI (a bar, a brace, a bad percent escape:
     * a transport may serve it and fail only when the URI is asked for). The request is then served as it is, and the span goes without the attributes that the URI would give.
     */
    private static URI requestUri(UriInfo uriInfo) {
        try {
            return uriInfo.getRequestUri();
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    /**
     * The request property that holds the end-of-request action, a {@link Runnable} that the transport runs on the
     * thread of the request once the dispatch is over, on every path (Cassini).
     */
    static final String REQUEST_COMPLETED_PROPERTY = "io.vidocq.cassini.requestCompleted";

    /** Ends the span of the request if the response filter has not, then runs the action registered before. */
    private static Runnable endOfRequest(ContainerRequestContext requestContext, Object previous) {
        if (!(previous instanceof Runnable other)) {
            return () -> HumboldtServerResponseFilter.end(requestContext);
        }
        return () -> {
            try {
                HumboldtServerResponseFilter.end(requestContext);
            } finally {
                other.run();
            }
        };
    }

    /** Templated HTTP route property — used by {@link HumboldtServerResponseFilter} for the Histogram. */
    public static final String HTTP_ROUTE_PROPERTY = "io.vidocq.humboldt.rest.httpRoute";
    /** url.scheme property — used by {@link HumboldtServerResponseFilter} for the Histogram. */
    public static final String URL_SCHEME_PROPERTY = "io.vidocq.humboldt.rest.urlScheme";

    /** Property used by {@link HumboldtServerResponseFilter} to compute the HTTP duration. */
    public static final String START_NANOS_PROPERTY = "io.vidocq.humboldt.rest.startNanos";

    /**
     * Reconstructs the {@code http.route} from the {@link Path} annotations on the matched
     * resource class and resource method (via {@link ResourceInfo}), prefixed with the
     * deployment base path.
     * <p>
     * Example: class {@code @Path("/parent")} + method {@code @Path("/{id}")},
     * call {@code /context-root/parent/123} → route = {@code "/context-root/parent/{id}"}.
     * <p>
     * Note: the standard JAX-RS spec does not expose {@code getMatchedTemplates()}
     * (only present in RestEasy), hence the manual introspection.
     *
     * @return the templated route, or {@code null} if no resource was matched
     *         (pre-matching filter or 404 error).
     */
    // Identity on purpose: the no-op propagator is a singleton, which an equal custom propagator is not.
    @SuppressWarnings("ReferenceEquality")
    private static boolean isNoop(TextMapPropagator propagator) {
        return propagator == TextMapPropagator.noop();
    }

    private static String buildRoute(UriInfo uriInfo, ResourceInfo resourceInfo) {
        if (resourceInfo == null) return null;
        Class<?> resourceClass = resourceInfo.getResourceClass();
        Method resourceMethod = resourceInfo.getResourceMethod();
        if (resourceClass == null && resourceMethod == null) return null;

        String base = uriInfo.getBaseUri().getRawPath();
        if (base == null) base = "/";
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);

        StringBuilder sb = new StringBuilder(base);
        appendPathSegment(sb, resourceTemplate(resourceClass, resourceMethod));
        return sb.toString();
    }

    /** A matched resource method ({@code null} without one), and whether its resource class was known. */
    private record TemplateKey(Method method, boolean withClass) {
    }

    /**
     * The templates of the resource methods of a class. A {@link ClassValue} so that a class an application
     * reload drops is not held by this cache.
     */
    private static final ClassValue<Map<TemplateKey, String>> TEMPLATES = new ClassValue<>() {
        @Override
        protected Map<TemplateKey, String> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    /**
     * The {@code @Path} part of the route of a resource class and method, read once per resource method and cached
     * (BUG-20261102-01): the annotations of a class do not change, and reading them at every request is reflection
     * on the request path.
     */
    static String resourceTemplate(Class<?> resourceClass, Method resourceMethod) {
        Class<?> owner = resourceClass != null ? resourceClass : resourceMethod.getDeclaringClass();
        TemplateKey key = new TemplateKey(resourceMethod, resourceClass != null);
        return TEMPLATES.get(owner).computeIfAbsent(key, ignored -> readTemplate(resourceClass, resourceMethod));
    }

    private static String readTemplate(Class<?> resourceClass, Method resourceMethod) {
        StringBuilder sb = new StringBuilder();
        if (resourceClass != null) {
            Path classPath = resourceClass.getAnnotation(Path.class);
            if (classPath != null) appendPathSegment(sb, classPath.value());
        }
        if (resourceMethod != null) {
            Method annotated = annotatedMethod(resourceMethod);
            Path methodPath = annotated.getAnnotation(Path.class);
            if (methodPath != null) appendPathSegment(sb, methodPath.value());
        }
        return sb.toString();
    }

    /**
     * Jakarta REST 4.0 §3.6: the method whose JAX-RS annotations {@code method} uses. {@code method} itself when it
     * carries one; otherwise the first method of the same signature carrying one, up the superclasses, then in the
     * interfaces, a superclass winning over an interface. {@code ResourceInfo.getResourceMethod()} names the method
     * the request runs, which may take its {@code @Path} from the method it implements (BUG-20261205-97).
     */
    static Method annotatedMethod(Method method) {
        if (hasJaxRsAnnotation(method)) return method;
        for (Class<?> c = method.getDeclaringClass().getSuperclass(); c != null && c != Object.class;
                c = c.getSuperclass()) {
            Method found = declaredWithAnnotations(c, method);
            if (found != null) return found;
        }
        for (Class<?> c = method.getDeclaringClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Method found = inInterfaces(c.getInterfaces(), method);
            if (found != null) return found;
        }
        return method;
    }

    private static Method inInterfaces(Class<?>[] interfaces, Method method) {
        for (Class<?> i : interfaces) {
            Method found = declaredWithAnnotations(i, method);
            if (found == null) found = inInterfaces(i.getInterfaces(), method);
            if (found != null) return found;
        }
        return null;
    }

    private static Method declaredWithAnnotations(Class<?> type, Method method) {
        try {
            Method declared = type.getDeclaredMethod(method.getName(), method.getParameterTypes());
            return hasJaxRsAnnotation(declared) ? declared : null;
        } catch (NoSuchMethodException _) {
            return null;
        }
    }

    private static boolean hasJaxRsAnnotation(Method method) {
        for (java.lang.annotation.Annotation a : method.getAnnotations()) {
            Class<? extends java.lang.annotation.Annotation> type = a.annotationType();
            if (type.getPackageName().startsWith("jakarta.ws.rs")
                    || type.isAnnotationPresent(jakarta.ws.rs.HttpMethod.class)) {
                return true;
            }
        }
        return false;
    }

    private static void appendPathSegment(StringBuilder sb, String segment) {
        if (segment == null || segment.isEmpty()) return;
        // Normalisation to avoid double slashes: e.g. @Path("/")
        // on the class + @Path("/span") on the method → "/ctx/" + "/span" = "/ctx//span".
        boolean sbEndsSlash = !sb.isEmpty() && sb.charAt(sb.length() - 1) == '/';
        boolean segStartsSlash = segment.startsWith("/");
        if (sbEndsSlash && segStartsSlash) {
            sb.append(segment, 1, segment.length());
        } else if (!sbEndsSlash && !segStartsSlash) {
            sb.append('/').append(segment);
        } else {
            sb.append(segment);
        }
    }

    /**
     * Reconstructs the absolute path as seen by the client: {@code baseUri.path + uriInfo.path}.
     * <p>
     * Avoids losing the context root on some in-process JAX-RS stacks that return
     * an already-stripped {@code requestUri} (Cassini, Helidon embedded).
     */
    private static String buildFullPath(UriInfo uriInfo) {
        String relative = uriInfo.getPath(); // without leading slash
        URI base = uriInfo.getBaseUri();
        String basePath = (base != null) ? base.getRawPath() : "/";
        if (basePath == null || basePath.isEmpty()) basePath = "/";
        if (basePath.endsWith("/")) basePath = basePath.substring(0, basePath.length() - 1);
        if (relative == null || relative.isEmpty()) {
            return basePath.isEmpty() ? "/" : basePath;
        }
        if (relative.startsWith("/")) return basePath + relative;
        return basePath + "/" + relative;
    }

    private static boolean isDefaultPortForScheme(int port, String scheme) {
        return (HTTP.equalsIgnoreCase(scheme) && port == 80)
                || (HTTPS.equalsIgnoreCase(scheme) && port == 443);
    }

    protected Tracer tracer() {
        return openTelemetry().getTracer("io.vidocq.microprofile.humboldt.rest");
    }

    protected OpenTelemetry openTelemetry() {
        return GlobalOpenTelemetry.get();
    }

    protected io.opentelemetry.context.propagation.ContextPropagators propagatorsAdapter() {
        return W3CPropagators.get();
    }
}
