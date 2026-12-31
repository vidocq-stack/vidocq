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
package io.vidocq.jakartaee.cassini.tck.arquillian;

import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.ForwardingRequest;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.Provider;
import org.jboss.arquillian.container.spi.client.container.DeployableContainer;
import org.jboss.arquillian.container.spi.client.container.DeploymentException;
import org.jboss.arquillian.container.spi.client.protocol.ProtocolDescription;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.arquillian.container.spi.client.protocol.metadata.ProtocolMetaData;
import org.jboss.arquillian.container.spi.client.protocol.metadata.Servlet;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.Node;
import org.jboss.shrinkwrap.api.asset.Asset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.jboss.shrinkwrap.descriptor.api.Descriptor;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Arquillian adapter that deploys a TCK {@link WebArchive} the way the product assembles a REST application: the
 * {@link Application} of the archive goes to {@link CassiniStack#builder()}, which registers its resources, its
 * providers and its features, and Cassini's Chappe adapter ({@link ChappeHttpAdapter}) serves the stack. The TCK
 * therefore certifies the builder every host uses.
 *
 * <p>What remains here is what a container does around the stack, never inside it:</p>
 * <ul>
 *   <li>it loads the classes of {@code WEB-INF/classes} and makes the {@code Application} subclass among them;</li>
 *   <li>when that {@code Application} lists no class and no singleton, or when the archive has none, it discovers the
 *       {@code @Path} and {@code @Provider} classes of the archive (Jakarta REST 4.0 §2.3.2) and hands them to the
 *       stack through the {@link BeanProvider} SPI, as a CDI container does ({@link ArchiveClasses});</li>
 *   <li>it builds the stack with the class loader of the archive as the context class loader, as a container does for
 *       a web application, so that the stack finds the service providers the archive lists (§4.1.2,
 *       {@link ArchiveLoader});</li>
 *   <li>it mounts the stack under the context root, the archive name, followed by the {@code @ApplicationPath};</li>
 *   <li>it asks for the BASIC authentication a security constraint of {@code web.xml} requires
 *       ({@link BasicAuthHandler});</li>
 *   <li>it serves every archive deployed at the same time from one Chappe server, on port 8080.</li>
 * </ul>
 *
 * <p>This adapter used to assemble the stack itself, through {@code CassiniTestHarness}: it registered the providers
 * and configured the features in test code, so the TCK never ran the builder of the product, and a gap there stayed
 * green (BUG-20261218-02).</p>
 */
public class VidocqCassiniDeployableContainer implements DeployableContainer<VidocqContainerConfiguration> {

    private static final String CLASSES = "/WEB-INF/classes/";
    private static final String CLASS_SUFFIX = ".class";
    private static final String LOG_PREFIX = "[VidocqCassiniTCK] ";

    private VidocqContainerConfiguration config;

    /** Context prefix → handler of the archive mounted there; the shared dispatcher strips the prefix. */
    private final Map<String, Handler> contextHandlers = new LinkedHashMap<>();
    /** Archive name → context prefix (for undeploy). */
    private final Map<String, String> archivePrefixes = new LinkedHashMap<>();

    /** Single shared server on port 8080. */
    private Server sharedServer;
    private int sharedPort;

    @Override public Class<VidocqContainerConfiguration> getConfigurationClass() {
        return VidocqContainerConfiguration.class;
    }

    @Override public void setup(VidocqContainerConfiguration cfg) {
        this.config = cfg;
    }

    @Override public ProtocolDescription getDefaultProtocol() {
        return new ProtocolDescription("Servlet 3.0");
    }

    @Override public void start() {
        // the shared server starts with the first deployment
    }

    @Override public void stop() {
        stopSharedServer();
        contextHandlers.clear();
        archivePrefixes.clear();
    }

    @Override public ProtocolMetaData deploy(Archive<?> archive) throws DeploymentException {
        if (!(archive instanceof WebArchive war)) {
            throw new DeploymentException("only WebArchive supported, got " + archive.getClass());
        }
        List<Class<?>> classes = archiveClasses(war);
        Application application = application(classes);
        CassiniStack stack;
        try {
            stack = stack(war, application, classes);
        } catch (RuntimeException e) {
            throw new DeploymentException("The REST application of " + war.getName() + " does not start", e);
        }

        String prefix = contextRoot(war) + applicationPath(application);
        Handler handler = new ChappeHttpAdapter(stack.adapter());
        // §6.1 BASIC: the security constraints of web.xml are the container's, as on a Servlet container.
        String authPattern = basicAuthPattern(war);
        if (authPattern != null) {
            System.err.println(LOG_PREFIX + "BASIC auth wrap pattern=" + authPattern);
            handler = new BasicAuthHandler(handler, authPattern);
        }
        contextHandlers.put(prefix, handler);
        archivePrefixes.put(war.getName(), prefix);

        int port = Integer.getInteger("webServerPort", 8080);
        restartSharedServer(port);

        String baseUrl = "http://" + config.getHost() + ":" + port + prefix;
        System.err.println(LOG_PREFIX + "deploy archive=" + war.getName()
                + " application=" + (application == null ? "-" : application.getClass().getName())
                + " routes=" + stack.routes().size() + " baseUrl=" + baseUrl);

        ProtocolMetaData pmd = new ProtocolMetaData();
        HTTPContext ctx = new HTTPContext(config.getHost(), port);
        ctx.add(new Servlet(application == null ? "_cassini" : application.getClass().getSimpleName(),
                prefix.isEmpty() ? "/" : prefix));
        pmd.addContext(ctx);
        return pmd;
    }

    @Override public void undeploy(Archive<?> archive) {
        String prefix = archivePrefixes.remove(archive.getName());
        if (prefix != null) contextHandlers.remove(prefix);
        if (contextHandlers.isEmpty()) {
            stopSharedServer();
        } else {
            restartSharedServer(sharedPort);
        }
    }

    @Override public void deploy(Descriptor descriptor) {
        // the TCK deploys archives only
    }

    @Override public void undeploy(Descriptor descriptor) {
        // the TCK deploys archives only
    }

    /**
     * The stack of the archive, built as a host builds it: the {@code Application}, the classes a deployment discovers
     * when it lists none, and the class loader of the archive as the context class loader, through which the stack
     * finds the service providers the archive lists (§4.1.2).
     */
    private static CassiniStack stack(WebArchive war, Application application, List<Class<?>> classes) {
        CassiniStack.Builder builder = CassiniStack.builder();
        if (application != null) builder.application(application);
        if (application == null || listsNothing(application)) {
            builder.beanProvider(new ArchiveClasses(discovered(classes)));
        }
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(new ArchiveLoader(previous, war));
        try {
            return builder.build();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    /**
     * The class loader of an archive, as a container gives a web application its own: its classes are those of the
     * test class loader, which sees the TCK jar, and the resources of {@code WEB-INF/classes} come from the archive,
     * its {@code META-INF/services} files among them.
     */
    private static final class ArchiveLoader extends ClassLoader {
        private final WebArchive war;

        ArchiveLoader(ClassLoader parent, WebArchive war) {
            super(parent);
            this.war = war;
        }

        @Override protected URL findResource(String name) {
            Node node = war.get(CLASSES + name);
            if (node == null || node.getAsset() == null) return null;
            Asset asset = node.getAsset();
            try {
                return URL.of(URI.create("archive:/" + war.getName() + CLASSES + name), new URLStreamHandler() {
                    @Override protected URLConnection openConnection(URL url) {
                        return new URLConnection(url) {
                            @Override public void connect() {
                                // the asset is in memory
                            }

                            @Override public InputStream getInputStream() {
                                return asset.openStream();
                            }
                        };
                    }
                });
            } catch (MalformedURLException | IllegalArgumentException e) {
                System.err.println(LOG_PREFIX + "resource " + name + " of " + war.getName() + " left out: " + e);
                return null;
            }
        }

        @Override protected Enumeration<URL> findResources(String name) {
            URL url = findResource(name);
            return url == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(url));
        }
    }

    /** The classes of {@code WEB-INF/classes}, loaded by the test class loader, which sees the TCK jar. */
    private static List<Class<?>> archiveClasses(WebArchive war) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        List<Class<?>> classes = new ArrayList<>();
        for (Node node : war.getContent().values()) {
            String path = node.getPath().get();
            if (!path.startsWith(CLASSES) || !path.endsWith(CLASS_SUFFIX)) continue;
            String className = path.substring(CLASSES.length(), path.length() - CLASS_SUFFIX.length())
                    .replace('/', '.');
            try {
                classes.add(Class.forName(className, true, loader));
            } catch (ClassNotFoundException | LinkageError e) {
                System.err.println(LOG_PREFIX + "class " + className + " of " + war.getName()
                        + " left out: " + e);
            }
        }
        return classes;
    }

    /** The {@code Application} subclass of the archive, made with its constructor without arguments; else null. */
    private static Application application(List<Class<?>> classes) {
        for (Class<?> c : classes) {
            if (Application.class.isAssignableFrom(c) && !Application.class.equals(c)
                    && !Modifier.isAbstract(c.getModifiers())) {
                try {
                    return (Application) c.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException e) {
                    System.err.println(LOG_PREFIX + "application " + c.getName() + " cannot be made: " + e);
                }
            }
        }
        return null;
    }

    /** Whether {@code application} lists no class and no singleton: the deployment then discovers them (§2.3.2). */
    private static boolean listsNothing(Application application) {
        Set<Class<?>> classes = application.getClasses();
        Set<Object> singletons = application.getSingletons();
        return (classes == null || classes.isEmpty()) && (singletons == null || singletons.isEmpty());
    }

    /** The {@code @Path} and {@code @Provider} classes of the archive a deployment discovers (§2.3.2). */
    private static Set<Class<?>> discovered(List<Class<?>> classes) {
        Set<Class<?>> found = new LinkedHashSet<>();
        for (Class<?> c : classes) {
            if (c.isInterface() || Modifier.isAbstract(c.getModifiers())) continue;
            if (c.isAnnotationPresent(Path.class) || c.isAnnotationPresent(Provider.class)) found.add(c);
        }
        return found;
    }

    /**
     * The classes a deployment discovered, handed to the stack through the {@link BeanProvider} SPI, as a CDI
     * container hands its {@code @Path} and {@code @Provider} beans. The archive runs without CDI: no class is a bean,
     * so the stack makes every resource and provider itself.
     */
    private record ArchiveClasses(Set<Class<?>> classes) implements BeanProvider {
        @Override public <T> T getBean(Class<T> type) {
            throw new IllegalArgumentException(type.getName() + " is no bean: the archive runs without CDI");
        }

        @Override public Set<Class<?>> getResourceClasses() {
            return classes;
        }
    }

    /** The context root of the archive: {@code /} followed by its name without {@code .war}, or empty. */
    private static String contextRoot(WebArchive war) {
        String name = war.getName() == null ? "" : war.getName();
        if (name.endsWith(".war")) name = name.substring(0, name.length() - ".war".length());
        return name.isEmpty() ? "" : "/" + name;
    }

    /**
     * §2.3.2: the {@code @ApplicationPath} of the {@code Application} subclass, below the context root, decoded since
     * its value is URI-encoded (so that {@code %21} matches the {@code !} the client sends); empty without one.
     */
    private static String applicationPath(Application application) {
        ApplicationPath path = application == null ? null : application.getClass().getAnnotation(ApplicationPath.class);
        if (path == null) return "";
        String decoded = URLDecoder.decode(path.value(), StandardCharsets.UTF_8);
        while (decoded.endsWith("/")) decoded = decoded.substring(0, decoded.length() - 1);
        if (decoded.isEmpty()) return "";
        return decoded.startsWith("/") ? decoded : "/" + decoded;
    }

    /**
     * Reads {@code WEB-INF/web.xml}: when it declares a security constraint with {@code <auth-method>BASIC}, returns
     * a regex matching the protected paths (the shared dispatcher strips the context prefix first, so the regex has
     * none), otherwise null.
     */
    private static String basicAuthPattern(WebArchive war) {
        Node webXml = war.get("/WEB-INF/web.xml");
        if (webXml == null || webXml.getAsset() == null) return null;
        String content;
        try (InputStream in = webXml.getAsset().openStream()) {
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
        if (!content.contains("<auth-method>BASIC</auth-method>")) return null;
        Matcher constraint = Pattern.compile("<security-constraint>[\\s\\S]*?</security-constraint>").matcher(content);
        List<String> patterns = new ArrayList<>();
        while (constraint.find()) {
            Matcher urlPattern = Pattern.compile("<url-pattern>([^<]+)</url-pattern>").matcher(constraint.group());
            while (urlPattern.find()) {
                patterns.add(urlPattern.group(1).trim().replace(".", "\\.").replace("*", ".*"));
            }
        }
        return patterns.isEmpty() ? null : "^(" + String.join("|", patterns) + ")";
    }

    private void stopSharedServer() {
        if (sharedServer != null) {
            try {
                sharedServer.stop();
            } catch (RuntimeException e) {
                System.err.println(LOG_PREFIX + "the shared server failed while stopping: " + e);
            }
            sharedServer = null;
        }
    }

    /** Restarts the shared server with every context registered. */
    private void restartSharedServer(int port) {
        stopSharedServer();
        if (contextHandlers.isEmpty()) return;
        Handler dispatcher = new ContextDispatcher(Map.copyOf(contextHandlers));
        RuntimeException last = null;
        // A fixed port may remain in TIME_WAIT between deployments: 10 attempts, 100 ms apart.
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                sharedServer = Server.builder().host("127.0.0.1").port(port).handler(dispatcher).build();
                sharedServer.start();
                sharedPort = port;
                return;
            } catch (RuntimeException e) {
                last = e;
                pauseBeforeRetry();
            }
        }
        throw last;
    }

    private static void pauseBeforeRetry() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Hands a request to the archive mounted on the longest prefix of its path, the prefix stripped. */
    private record ContextDispatcher(Map<String, Handler> contexts) implements Handler {
        @Override public Response handle(Request request) throws Exception {
            String path = request.path() == null ? "/" : request.path();
            String bestPrefix = null;
            for (String prefix : contexts.keySet()) {
                if (path.startsWith(prefix) && (bestPrefix == null || prefix.length() > bestPrefix.length())) {
                    bestPrefix = prefix;
                }
            }
            if (bestPrefix == null) {
                return Response.builder().status(StatusCode.NOT_FOUND).body(Body.empty()).build();
            }
            String stripped = path.substring(bestPrefix.length());
            return contexts.get(bestPrefix).handle(mounted(request, bestPrefix, stripped.isEmpty() ? "/" : stripped));
        }

        /**
         * {@code request} as the archive mounted on {@code prefix} sees it, {@code below} that prefix. Everything else,
         * the per-request attributes among them (the {@code AuthInfo} of {@link BasicAuthHandler}), is the request's.
         */
        private static Request mounted(Request request, String prefix, String below) {
            return new ForwardingRequest() {
                @Override public Request delegate() { return request; }
                @Override public String path() { return below; }
                @Override public String contextPath() { return prefix; }
                @Override public String pathInfo() { return below; }
            };
        }
    }
}
