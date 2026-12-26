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
package io.vidocq.runtime.arquillian;

import io.vidocq.runtime.core.VidocqBootstrap;
import io.vidocq.vauban.core.container.VaubanContainer;
import org.jboss.arquillian.container.spi.client.container.DeployableContainer;
import org.jboss.arquillian.container.spi.client.container.DeploymentException;
import org.jboss.arquillian.container.spi.client.container.LifecycleException;
import org.jboss.arquillian.container.spi.client.protocol.ProtocolDescription;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.arquillian.container.spi.client.protocol.metadata.ProtocolMetaData;
import org.jboss.arquillian.container.spi.client.protocol.metadata.Servlet;
import org.jboss.shrinkwrap.api.Archive;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Embedded Arquillian container for Vidocq.
 * <p>
 * Starts a complete Vidocq server for each deployment through the exact same
 * path a real application uses: {@link VidocqBootstrap} discovers the
 * extensions present on the module path / classpath via {@code ServiceLoader}
 * and drives their lifecycle. The only harness-specific concessions are the
 * ones an in-memory ShrinkWrap deployment requires:
 * </p>
 * <ul>
 *   <li>the archive's classes are registered as additional CDI bean classes
 *       (a real application has them indexed at build time);</li>
 *   <li>the archive is materialized on disk and exposed through a deployment
 *       class loader installed as the thread context class loader, so archive
 *       resources (config files, keys, service files) are visible to the
 *       runtime as if they were on the application classpath;</li>
 *   <li>every {@code microprofile-config.properties} bundled in the archive is
 *       republished as system properties for the MP Config provider.</li>
 * </ul>
 */
public class VidocqEmbeddedContainer implements DeployableContainer<VidocqContainerConfig> {

    /** Read by the Servlet extension: the context path, and mount prefix, of the application. */
    private static final String SERVLET_CONTEXT_PATH = "vidocq.servlet.context-path";
    private static final int BIND_ATTEMPTS = 3;
    private static final String DEFAULT_HOST = "vidocq.chappe.listener.default.host";
    private static final String DEFAULT_PORT = "vidocq.chappe.listener.default.port";
    private static final String HTTPS_HOST = "vidocq.https.host";
    private static final String HTTPS_PORT = "vidocq.https.port";

    private VidocqContainerConfig config;
    private final Map<Archive<?>, DeploymentState> deployments = new LinkedHashMap<>();
    /** Where the JSP pages of each deployment were compiled, removed at undeploy. */
    private final Map<Archive<?>, java.nio.file.Path> pagesWork = new LinkedHashMap<>();

    /**
     * Everything created for one deployment, so deployments stay isolated and
     * undeploy can tear down exactly what deploy set up (the JWT TCK deploys
     * several archives over the life of one container).
     */
    private record DeploymentState(
            VidocqBootstrap bootstrap,
            int port,
            MaterializedDeployment materialized,
            ClassLoader previousContextClassLoader) {
    }

    @Override
    public Class<VidocqContainerConfig> getConfigurationClass() {
        return VidocqContainerConfig.class;
    }

    @Override
    public void setup(VidocqContainerConfig config) {
        this.config = config;
    }

    @Override
    public void start() throws LifecycleException {
        // Port allocation done at deploy time
    }

    @Override
    public void stop() throws LifecycleException {
        for (Archive<?> archive : List.copyOf(deployments.keySet())) {
            try {
                undeploy(archive);
            } catch (DeploymentException e) {
                throw new LifecycleException("Failed to undeploy " + archive.getName(), e);
            }
        }
    }

    @Override
    public ProtocolDescription getDefaultProtocol() {
        // Local: the deployment runs in this JVM, so in-container test classes
        // are executed directly and enriched by the registered TestEnrichers.
        return new ProtocolDescription("Local");
    }

    @Override
    public ProtocolMetaData deploy(Archive<?> archive) throws DeploymentException {
        MaterializedDeployment materialized = null;
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        try {
            // Surface the archive content (keys, static documents,
            // META-INF/services entries) on a deployment class loader. It stays
            // installed as the context class loader until undeploy: threads the
            // runtime spawns during start() inherit it, and lazy resource reads
            // (JWT keys, OpenAPI documents) keep working after boot.
            materialized = MaterializedDeployment.of(archive);

            // Bean classes handed to the boot: every ServiceLoader-registered BCE
            // first, then the archive classes (WEB-INF/classes AND WEB-INF/lib
            // jars — CDI treats bundled libraries as bean archives). Dynamic
            // archives are not APT-processed, so the BCEs must go through the
            // full build-compatible lifecycle (@Discovery..@Synthesis) scoped to
            // the archive classes — exactly what build-time codegen does for a
            // real application.
            List<String> beanClassNames = new ArrayList<>();
            beanClassNames.addAll(BuildCompatibleExtensions.discover(materialized.classLoader()));
            beanClassNames.addAll(materialized.beanClassNames());

            // Set system properties for the Chappe HTTP listener (consumed by
            // ChappeServerBootstrap). Cassini (rest-cassini-extension) mounts
            // on this listener via ChappeMountPoint.
            String contextPath = "/";
            if (config.isServletContextPerArchive()) {
                contextPath = contextPathOf(archive.getName());
                System.setProperty(SERVLET_CONTEXT_PATH, contextPath);
            }

            // The deployment's MicroProfile Config needs no special handling:
            // the archive is materialized on disk, so every
            // microprofile-config(-profile).properties and every
            // META-INF/services ConfigSource/Converter is visible to the MP
            // Config provider (ravel) through the deployment class loader
            // installed below. Surfacing entries as system properties (the
            // previous approach) is actively harmful — it promotes file
            // entries to ordinal 400, clobbers harness-provided system
            // properties (DefaultConfigSourceOrdinalTest's config_ordinal) and
            // breaks profile resolution (%dev. keys).
            Thread.currentThread().setContextClassLoader(materialized.classLoader());
            // A war without web.xml nor annotated component still hands its classes to an initializer.
            DeploymentApplicationLayer.roots(List.of(materialized.applicationRoot()));

            // The war's JSP pages, compiled by Ibarra when a runner puts its compiler on the class path: the
            // runtime finds Ibarra's engine and the pages in the layer DeploymentApplicationLayer gives it.
            if (WarJspPages.available()) {
                java.nio.file.Path work = MaterializedDeployment.createOwnerOnlyTempDirectory("vidocq-tck-jsp-");
                pagesWork.put(archive, work);
                WarJspPages.compile(materialized.root(), materialized.classLoader(), work)
                        .ifPresent(DeploymentApplicationLayer::set);
            }

            // Boot Vidocq with extracted classes. A free port is probed, then bound by the runtime
            // a little later: another process may take it in between ("Failed to bind"), which a
            // run of a few hundred boots meets. Such a boot is retried on another port.
            // The runtime configuration of the container, then, for an https one, its HTTPS listener: the tests are
            // told its port, and the plain HTTP listener stays next to it.
            config.configurationProperties().forEach(System::setProperty);
            VidocqBootstrap bootstrap;
            int port;
            for (int attempt = 1; ; attempt++) {
                port = config.getPort() == 0 ? findFreePort() : config.getPort();
                System.setProperty(DEFAULT_HOST, config.getHost());
                System.setProperty(DEFAULT_PORT, String.valueOf(port));
                if (config.isHttps()) {
                    port = findFreePort();
                    System.setProperty(HTTPS_HOST, config.getHost());
                    System.setProperty(HTTPS_PORT, String.valueOf(port));
                }
                bootstrap = VidocqBootstrap.create();
                if (started(bootstrap, beanClassNames, attempt)) {
                    break;
                }
            }

            // In-container tests (Local protocol) run outside any HTTP request,
            // but CDI TCK beans are frequently @RequestScoped. A servlet-based
            // Arquillian container would have an active request context around
            // each test; the embedded container activates it for the deployment
            // lifetime, like other embedded CDI containers do.
            VaubanContainer vauban = VaubanContainer.current();
            if (vauban != null) {
                vauban.requestContext().activate();
            }

            deployments.put(archive, new DeploymentState(
                    bootstrap, port, materialized, previousTccl));

            // Return protocol metadata with HTTP context
            HTTPContext httpContext = new HTTPContext(config.getHost(), port);
            httpContext.add(new Servlet("default", contextPath));
            for (DeploymentServlets contributor : java.util.ServiceLoader.load(DeploymentServlets.class)) {
                contributor.contribute(httpContext, contextPath);
            }
            ProtocolMetaData metadata = new ProtocolMetaData();
            metadata.addContext(httpContext);
            return metadata;

        } catch (Exception e) {
            Thread.currentThread().setContextClassLoader(previousTccl);
            clearListenerProperties();
            if (materialized != null) {
                closeQuietly(materialized);
            }
            DeploymentApplicationLayer.clear();
            deleteQuietly(pagesWork.remove(archive));
            throw new DeploymentException("Failed to deploy Vidocq application", e);
        }
    }

    /**
     * Configures and starts {@code bootstrap}: {@code false} when the port it probed was taken in between and another
     * attempt may follow, its failure rethrown otherwise.
     */
    private boolean started(VidocqBootstrap bootstrap, List<String> beanClassNames, int attempt) {
        try {
            bootstrap.configure(beanClassNames);
            bootstrap.start();
            return true;
        } catch (RuntimeException e) {
            if (config.getPort() != 0 || attempt == BIND_ATTEMPTS || !isBindFailure(e)) throw e;
            shutdownQuietly(bootstrap);
            return false;
        }
    }

    @Override
    public void undeploy(Archive<?> archive) throws DeploymentException {
        DeploymentState state = deployments.remove(archive);
        if (state == null) {
            return;
        }
        try {
            state.bootstrap().shutdown();
        } finally {
            Thread.currentThread().setContextClassLoader(state.previousContextClassLoader());
            clearListenerProperties();
            closeQuietly(state.materialized());
            DeploymentApplicationLayer.clear();
            deleteQuietly(pagesWork.remove(archive));
        }
    }

    /** Clears the system properties a deployment set: the listeners, the context path, the configuration. */
    private void clearListenerProperties() {
        for (String key : List.of(DEFAULT_HOST, DEFAULT_PORT, HTTPS_HOST, HTTPS_PORT, SERVLET_CONTEXT_PATH)) {
            System.clearProperty(key);
        }
        config.configurationProperties().keySet().forEach(System::clearProperty);
    }

    /** Removes {@code root} and what is under it; nothing for {@code null}. */
    private static void deleteQuietly(java.nio.file.Path root) {
        if (root == null) return;
        try (var files = java.nio.file.Files.walk(root)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(VidocqEmbeddedContainer::deleteIfPossible);
        } catch (IOException _) {
            // A temporary directory left behind is harmless.
        }
    }

    private static void deleteIfPossible(java.nio.file.Path file) {
        try {
            java.nio.file.Files.deleteIfExists(file);
        } catch (IOException _) {
            // A temporary file left behind is harmless; its directory then stays too.
        }
    }

    /** The context path a servlet container gives an archive: {@code /<name>}, without {@code .war}. */
    static String contextPathOf(String archiveName) {
        String name = archiveName.endsWith(".war") ? archiveName.substring(0, archiveName.length() - 4) : archiveName;
        return "/" + name;
    }

    /** Whether {@code failure} comes from a listener that could not bind its port. */
    static boolean isBindFailure(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("Failed to bind")) return true;
        }
        return false;
    }

    private static void shutdownQuietly(VidocqBootstrap bootstrap) {
        try {
            bootstrap.shutdown();
        } catch (RuntimeException _) {
            // A boot that failed to start may have nothing to stop.
        }
    }

    private static void closeQuietly(MaterializedDeployment materialized) {
        try {
            materialized.close();
        } catch (IOException _) {
            // Temp files are cleaned up by the OS eventually; never fail a test on this.
        }
    }

    private int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException _) {
            return 18080; // fallback
        }
    }
}
