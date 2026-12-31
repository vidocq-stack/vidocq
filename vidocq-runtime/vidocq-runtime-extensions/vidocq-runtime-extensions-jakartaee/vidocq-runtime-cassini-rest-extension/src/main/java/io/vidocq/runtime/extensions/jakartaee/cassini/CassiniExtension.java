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
package io.vidocq.runtime.extensions.jakartaee.cassini;

import io.vidocq.runtime.spi.ContainerCustomizer;
import io.vidocq.jakartaee.cassini.cdi.vauban.VaubanBeanProvider;
import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeListener;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeMountPoint;
import io.vidocq.runtime.extensions.essentials.chappe.spi.ChainableHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountOrder;
import io.vidocq.runtime.extensions.jakartaee.cassini.live.RestMount;
import io.vidocq.runtime.extensions.jakartaee.cassini.live.RestMounts;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.ws.rs.core.Application;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Vidocq Runtime extension which connects Cassini (Jakarta REST 4.0 standalone) to the
 * Chappe HTTP engine via {@link ChappeHttpAdapter} — legacy auto-mount route.
 *
 * <p>Priority 500: runs after {@code ChappeEngineExtension} and before
 * {@code ChappeServerBootstrap}, in order to contribute a JAX-RS handler to the
 * {@link ChappeMountPoint}.
 *
 * <p>The bootstrap goes through the public SPI {@link CassiniStack#builder()}:
 * cassini-core provides the {@code BuilderFactory} via ServiceLoader, and a
 * {@link VaubanBeanProvider} built on the {@code VaubanContainer} of
 * runtime exposes discovered {@code @Path}/{@code @Provider} resources
 * by CDI.
 *
 * <h3>Configuration</h3>
 * <ul>
 *   <li>{@code vidocq.rest.context-path} — mount prefix (default: {@code /})</li>
 *   <li>{@code vidocq.rest.listener} — target Chappe listener (default: {@link ChappeListener#DEFAULT})</li>
 * </ul>
 *
 * <p><b>Deactivation:</b> as soon as a declarative mount {@code vidocq.http.mount.<n>.type=restful}
 * is present in the config, this extension gives way to
 * {@code ChappeMountConfigExtension} to avoid a double mount.</p>
 *
 * <p><b>Startup report:</b> writes the {@code rest} section — the routes of every Cassini stack mounted
 * during the boot, this extension's and the declarative {@code type=restful} mounts', in match order, with
 * the resource and provider classes. The live panel of the dev console, each mount's requests, status classes,
 * requests in flight and time in handlers from {@code CassiniStack.statistics()}, moved to the
 * {@code vidocq-runtime-cassini-rest-extension-dev} companion (Vidocq/vidocq#143), which only {@code vidocq:dev}
 * adds.</p>
 */
public final class CassiniExtension implements VidocqExtension, StartupReportContributor {

    static final String SECTION_ID = "rest";
    static final String SECTION_TITLE = "REST (Cassini)";

    private static final System.Logger LOG = System.getLogger(CassiniExtension.class.getName());

    /** The name the report gives the automatic mount, after the keys that configure it. */
    static final String AUTO_MOUNT = "vidocq.rest";

    private String contextPath = "/";
    private String listener = ChappeListener.DEFAULT;
    private String restMode = "";
    /** The rank of the automatic mount among the mounts of its prefix (vidocq#802). */
    private int order = MountOrder.RESTFUL;
    /** Where the start's WARNINGs go: the log, or what a test records. */
    private final Consumer<String> warning;

    /** The extension {@link java.util.ServiceLoader} creates. */
    public CassiniExtension() {
        this(message -> LOG.log(System.Logger.Level.WARNING, message));
    }

    /** An extension whose start WARNINGs go to {@code warning}. */
    CassiniExtension(Consumer<String> warning) {
        this.warning = warning;
    }

    @Override
    public String name() {
        return "rest-cassini";
    }

    @Override
    public int priority() {
        return 500;
    }

    @Override
    public void configure(VidocqConfig config) {
        this.contextPath = config.getValue("vidocq.rest.context-path").orElse("/");
        this.listener = config.getValue("vidocq.rest.listener").orElse(ChappeListener.DEFAULT);
        this.restMode = config.getValue(RestMode.PROPERTY).orElse("");
        this.order = parseOrder(config.getValue(ORDER_KEY).orElse(String.valueOf(MountOrder.RESTFUL)));
    }

    /** The key of the rank of the automatic mount among the mounts of its prefix. */
    static final String ORDER_KEY = "vidocq.rest.order";

    static int parseOrder(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(ORDER_KEY + "=" + value + " is not an integer", e);
        }
    }

    @Override
    public void beforeStart(ContainerCustomizer container) {
        // Nothing to add to the container: the REST stack is mounted by onStart, once the container runs.
    }

    @Override
    public void onStart(ExtensionContext context) {
        boolean servletMode = RestMode.of(restMode, Thread.currentThread().getContextClassLoader()) == RestMode.SERVLET;
        // In servlet mode the application's resources are cassini-servlet's with or without a declarative restful
        // mount, which may serve the operations endpoints only (BUG-20261210-121): its checks run in both cases.
        boolean servedAsServlet = servletMode && checkServletMode(context);
        if (hasDeclarativeCassiniMount(context)) {
            LOG.log(System.Logger.Level.INFO,
                    "A declarative vidocq.http.mount.<name>.type=restful mount is configured: the automatic REST mount"
                            + " is not made.");
            return;
        }

        if (servletMode) {
            if (servedAsServlet) {
                LOG.log(System.Logger.Level.INFO,
                        "The REST resources are served as a Servlet of the Foy deployment (cassini-servlet): "
                                + "nothing is mounted on Chappe for them. {0}=chappe mounts them on Chappe instead.",
                        RestMode.PROPERTY);
            }
            return;
        }

        BeanProvider beanProvider = new VaubanBeanProvider(container(context));
        Set<Class<?>> resourceClasses = beanProvider.getResourceClasses();
        // The Application whose @ApplicationPath is mounted: the stack serves what it lists, its providers and its
        // features; built from the beans alone, it ignored them (vidocq-security-scans#101).
        Application application = ApplicationPaths.mountedApplication(Thread.currentThread().getContextClassLoader(),
                context.beanManager());
        if (resourceClasses.isEmpty() && !ApplicationPaths.lists(application)) {
            LOG.log(System.Logger.Level.INFO,
                    "No @Path beans discovered — Cassini REST extension inactive");
            return;
        }

        CassiniStack.Builder builder = CassiniStack.builder().beanProvider(beanProvider);
        if (application != null) builder.application(application);
        CassiniStack stack = builder.build();

        ChappeHttpAdapter bridge = adapter(stack, container(context));

        // JAX-RS §2.3: an Application subclass's @ApplicationPath defines the
        // base URI of the resources. Honour it when the mount prefix was not
        // explicitly configured (vidocq.rest.context-path always wins).
        String effectiveContextPath = contextPath;
        if ("/".equals(contextPath)) {
            String applicationPath = ApplicationPaths.resolve(Thread.currentThread().getContextClassLoader(),
                    context.beanManager());
            if (applicationPath != null) {
                effectiveContextPath = applicationPath;
            }
        }
        String mountPrefix = "/".equals(effectiveContextPath) ? "" : effectiveContextPath;
        // Shares its prefix (vidocq#802): a path no resource matches goes to the next mount of the prefix.
        ChappeMountPoint.instance().mountShared(listener, mountPrefix, ChainableHandler.of(bridge, bridge::serves),
                true, order, AUTO_MOUNT);
        RestMount mount = RestMount.of(AUTO_MOUNT, listener, mountPrefix, true, resourceClasses, stack.routes(),
                stack.statistics().orElse(null));
        RestMounts.register(mount);

        // The classes the bean provider hands Cassini are its @Path resources and its @Provider classes: counted
        // apart, as the rest section of the startup report counts them (BUG-20261030-04).
        LOG.log(System.Logger.Level.INFO,
                "Cassini REST extension mounted on listener={0} prefix={1} ({2} resource class(es), {3} provider(s))",
                listener, mountPrefix.isEmpty() ? "/" : mountPrefix, mount.resources().size(),
                mount.providers().size());
    }

    /**
     * The resources are a Servlet of the Foy deployment, one per {@code @ApplicationPath} application, which
     * cassini-servlet registers and creates. The start stops when it could not create one (BUG-20261211-72), and warns
     * when there is none, since nothing serves the resources then (BUG-20261211-71). A WARNING, not a failure: a
     * {@code web.xml} may declare the Servlet itself, which this extension does not see.
     *
     * @return whether an application serves the resources as a Servlet; {@code false} once warned
     */
    private boolean checkServletMode(ExtensionContext context) {
        List<Class<?>> applications = ApplicationPaths.applications(Thread.currentThread().getContextClassLoader(),
                context.beanManager());
        List<Class<?>> notExported = ServletModeApplications.notExportedToServletModule(applications);
        if (!notExported.isEmpty()) {
            throw new IllegalStateException(ServletModeApplications.notExportedMessage(notExported));
        }
        var unserved = ServletModeApplications.unserved(applications,
                new VaubanBeanProvider(container(context)).getResourceClasses());
        unserved.ifPresent(warning);
        return unserved.isEmpty();
    }

    /**
     * The Vauban container of the boot, which Cassini hands to its engine adapter, {@code cassini-cdi-vauban}: a type of
     * the container, outside the runtime SPI (Vidocq/vidocq#1175).
     */
    static VaubanContainer container(ExtensionContext context) {
        return context.engine(VaubanContainer.class).orElseThrow(
                () -> new IllegalStateException("Cassini runs on the Vauban container, and this boot has none"));
    }

    /**
     * The handler of a mount, which serves each request in the request context of the container: the only one that
     * fires the {@code @Initialized}, {@code @BeforeDestroyed} and {@code @Destroyed(RequestScoped.class)} events
     * (CDI 4.1 §6.7.1). A {@code RequestContext} of its own activated the scope without a word, so the transaction a
     * resource left active was never rolled back (BUG-20261204-50). The context ends with the dispatch, streamed and
     * asynchronous responses included, on the thread it began on.
     */
    static ChappeHttpAdapter adapter(CassiniStack stack, VaubanContainer container) {
        return new ChappeHttpAdapter(stack.adapter(), container.requestContext()::runInScope);
    }

    @Override
    public void onStop() {
        RestMounts.clear();
        // Cassini's route/adapter discovery caches are static and keyed by application
        // Class objects. On an in-JVM hot reload (dev mode, layer re-creation) the next
        // deployment carries NEW classes from a fresh loader — stale keys would miss and
        // dispatch would fall back to reflection against encapsulated packages.
        io.vidocq.jakartaee.cassini.runtime.CassiniMaintenance.resetDiscoveryCaches();
    }

    @Override
    public String id() {
        return SECTION_ID;
    }

    @Override
    public String title() {
        return SECTION_TITLE;
    }

    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        RestStartupSection.write(RestMounts.all(), CassiniExtension::advertisedPages, context, section);
    }

    /** The pages other extensions advertised on a listener; none when the Chappe engine is not installed. */
    private static List<ChappeMountPoint.Page> advertisedPages(String listener) {
        try {
            return ChappeMountPoint.instance().pages(listener);
        } catch (IllegalStateException _) {
            return List.of();
        }
    }

    private static boolean hasDeclarativeCassiniMount(ExtensionContext context) {
        var config = context.config();
        for (String key : config.getPropertyNames()) {
            if (!key.startsWith("vidocq.http.mount.") || !key.endsWith(".type")) continue;
            if ("restful".equals(config.getValue(key, String.class, ""))) return true;
        }
        return false;
    }
}
