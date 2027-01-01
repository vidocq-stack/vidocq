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

import io.vidocq.jakartaee.cassini.cdi.vauban.VaubanBeanProvider;
import io.vidocq.jakartaee.cassini.cdi.vauban.VaubanRequestScopeFilter;
import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.ChainableHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountOrder;
import io.vidocq.runtime.extensions.jakartaee.cassini.live.RestMount;
import io.vidocq.runtime.extensions.jakartaee.cassini.live.RestMounts;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.Provider;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Provider {@code MountHandlerProvider} of type {@code restful} (Jakarta
 * RESTful Web Services) — Cassini implementation mounted on Chappe with a
 * {@link BeanProvider} Vauban from the Vidocq Runtime.
 *
 * <p>The {@code type} describes the <b>standard contract</b> (JAX-RS / Jakarta
 * RESTful Web Services), not the implementation. When another provider Jakarta
 * REST will be added (ex. Jersey, RESTEasy), it will also declare
 * {@code type() = "restful"}; the selection will then be made via the property
 * optional {@code vidocq.http.mount.<name>.impl=<id>} (to enter the
 * day when several implementations will co-exist).</p>
 *
 * <h3>Supported properties</h3>
 * <pre>{@code
 * vidocq.http.mount.<name>.type = restful
 * vidocq.http.mount.<name>.path = /api          # default: / via the reader
 * # Optional per-mount resource scoping (CSV of package prefixes). When set, the
 * # discovered @Path beans are filtered so a mount exposes only a subset; every
 * # @Provider applies to every mount, whatever its package. What the deployment's Application lists is scoped the
 * # same way: a resource it lists outside the packages of the mount is not served:
 * vidocq.http.mount.<name>.include-packages = io.vidocq.runtime.extensions.microprofile.knock
 * vidocq.http.mount.<name>.exclude-packages = io.vidocq.runtime.extensions.microprofile.knock
 * # Lets e.g. MicroProfile Health mount at /health while the app REST stays at /api.
 * # When vidocq.rest.mode resolves to servlet, a mount that would serve resources of the application stops the start
 * # (it is served by Chappe, outside the security of Foy), unless it opts in:
 * vidocq.http.mount.<name>.outside-servlet-security = true
 * }</pre>
 */
public final class CassiniMountHandlerProvider implements MountHandlerProvider {

    private static final System.Logger LOG = System.getLogger(CassiniMountHandlerProvider.class.getName());

    /**
     * The opt-in of a mount to serve resources of the application on Chappe, outside the security of the Foy
     * deployment, when the REST resources are a Servlet of it (BUG-20261210-121).
     */
    static final String OUTSIDE_SERVLET_SECURITY = "outside-servlet-security";

    /** The prefix of the keys of a declarative mount. */
    private static final String MOUNT_KEYS = "vidocq.http.mount.";

    /**
     * The packages of the platform's own operations endpoints, which a mount may serve outside the security of Foy:
     * MicroProfile Health (Knock), Metrics (Dirac) and OpenAPI (Grimm). Every other resource is the application's.
     */
    static final List<String> OPERATIONS_PACKAGES = List.of("io.vidocq.microprofile.knock", "io.vidocq.microprofile.dirac", "io.vidocq.microprofile.grimm");

    /**
     * The packages of the providers Vidocq ships, which apply to every mount by design: those of its bricks and of its
     * runtime extensions. Not the whole of {@code io.vidocq}, which third-party extensions and applications may use.
     */
    static final List<String> VIDOCQ_PROVIDER_PACKAGES = List.of("io.vidocq.jakartaee.bodoni", "io.vidocq.jakartaee.cassini",
            "io.vidocq.microprofile.cervantes", "io.vidocq.jakartaee.champollion", "io.vidocq.transport.chappe", "io.vidocq.microprofile.cyrano", "io.vidocq.microprofile.dirac",
            "io.vidocq.erasmus", "io.vidocq.jakartaee.foy", "io.vidocq.microprofile.grimm", "io.vidocq.microprofile.heisenberg", "io.vidocq.microprofile.humboldt",
            "io.vidocq.jakartaee.ibarra", "io.vidocq.jakartaee.kerckhoffs", "io.vidocq.microprofile.knock", "io.vidocq.jakartaee.mansart", "io.vidocq.jakartaee.noether",
            "io.vidocq.jakartaee.peano", "io.vidocq.microprofile.ravel", "io.vidocq.jakartaee.tassis", "io.vidocq.jakartaee.vauban",
            "io.vidocq.runtime.extensions");

    private static final String PATH = Path.class.getName();
    private static final String PROVIDER = Provider.class.getName();

    @Override
    public String type() {
        return "restful";
    }

    @Override
    public Handler create(MountConfig cfg) {
        VaubanContainer container = CassiniExtension.container(cfg.extensionContext());
        BeanProvider base = new VaubanBeanProvider(container);

        List<String> include = cfg.properties("include-packages", String.class);
        List<String> exclude = cfg.properties("exclude-packages", String.class);
        // The Application of the @ApplicationPath, as the automatic mount reads it: the stack serves what it lists,
        // its providers, features and properties. Built from the beans alone, a declarative mount ran no filter the
        // Application listed and served the beans it left out (vidocq-security-scans#349, F302).
        Application application = ApplicationPaths.mountedApplication(Thread.currentThread().getContextClassLoader(),
                container.getBeanManager());
        BeanProvider beanProvider = base;
        if (!include.isEmpty() || !exclude.isEmpty()) {
            var scoped = new PackageScopedBeanProvider(cfg.name(), base, container::indexedAnnotationNames, include,
                    exclude);
            outsideProvidersWarning(cfg.name(), scoped.providersOutside())
                    .ifPresent(warning -> LOG.log(System.Logger.Level.WARNING, warning));
            beanProvider = scoped;
            // What the Application lists is served by the stack whatever the bean provider says: the package scope
            // applies to it too.
            if (application != null) application = new PackageScopedApplication(application, scoped::servesListed);
        }

        RestMode mode = RestMode.of(cfg.vidocqConfig().getValue(RestMode.PROPERTY, String.class, ""),
                Thread.currentThread().getContextClassLoader());
        boolean outsideServletSecurity = cfg.property(OUTSIDE_SERVLET_SECURITY, Boolean.class, false);
        if (mode == RestMode.SERVLET) {
            // Every class the stack serves: the bean provider's, and those the Application lists.
            Set<Class<?>> served = new LinkedHashSet<>(beanProvider.getResourceClasses());
            if (application != null) addListed(served, application);
            List<String> resources = applicationResources(served, container::indexedAnnotationNames);
            servletModeWarning(cfg.name(), outsideServletSecurity, resources)
                    .ifPresent(warning -> LOG.log(System.Logger.Level.WARNING, warning));
        }
        ignoredOptInNotice(cfg.name(), mode, outsideServletSecurity)
                .ifPresent(notice -> LOG.log(System.Logger.Level.WARNING, notice));

        CassiniStack.Builder builder = CassiniStack.builder().beanProvider(beanProvider);
        if (application != null) builder.application(application);
        CassiniStack stack = builder.build();
        // Chappe strips the prefix unless strip-prefix=false (ChappeMountConfigExtension reads the same key).
        boolean stripPrefix = cfg.property("strip-prefix", Boolean.class, true);
        RestMounts.register(RestMount.of(cfg.name(), cfg.listener(), cfg.prefix(), stripPrefix,
                beanProvider.getResourceClasses(), stack.routes(), stack.statistics().orElse(null)));
        ChappeHttpAdapter adapter = CassiniExtension.adapter(stack, CassiniExtension.container(cfg.extensionContext()));
        // Shares its prefix (vidocq#802): a path no resource matches goes to the next mount of the prefix.
        return ChainableHandler.of(adapter, adapter::serves);
    }

    /** Adds to {@code classes} the classes and the singletons' classes {@code application} lists. */
    @SuppressWarnings({"deprecation", "java:S1874"}) // getSingletons, deprecated, is still how an Application lists
    private static void addListed(Set<Class<?>> classes, Application application) {
        classes.addAll(application.getClasses());
        application.getSingletons().forEach(singleton -> classes.add(singleton.getClass()));
    }

    @Override
    public int order() {
        return MountOrder.RESTFUL;
    }

    /**
     * The resources of the application among the classes a mount hands Cassini, by name: the {@code @Path} classes
     * outside {@link #OPERATIONS_PACKAGES}, and every class the deployment's index does not know but the request scope
     * filter of the Vauban bean provider, since nothing tells it is not a resource.
     *
     * @param classes     the resource and provider classes of the mount
     * @param annotations the names of the annotations declared on a class, empty when the index does not know it
     */
    static List<String> applicationResources(Set<Class<?>> classes,
                                             Function<Class<?>, Optional<Set<String>>> annotations) {
        List<String> resources = new ArrayList<>();
        for (Class<?> c : classes) {
            boolean resource = annotationsOf(c, annotations).map(names -> names.contains(PATH)).orElse(true);
            if (resource && !inPackages(OPERATIONS_PACKAGES, c.getPackageName())) {
                resources.add(c.getName());
            }
        }
        return resources;
    }

    /**
     * What a mount that serves {@code resources} of the application does when the REST resources are a Servlet of the
     * Foy deployment (BUG-20261210-121): Chappe asks the mount before Foy, so it would serve them without Foy's
     * filters, security constraints and authentication. Without the opt-in, the start stops; with it, the start warns.
     *
     * @return the warning of a mount that opted in, empty when it serves no resource of the application
     * @throws IllegalStateException when the mount serves resources of the application and did not opt in
     */
    static Optional<String> servletModeWarning(String mount, boolean optedIn, List<String> resources) {
        if (resources.isEmpty()) {
            return Optional.empty();
        }
        String outside = mountLabel(mount) + " (type=restful) serves resources of the application on Chappe, before"
                + " the Servlet deployment and outside its security (servlet filters, security constraints,"
                + " authentication), while " + RestMode.PROPERTY + " resolves to servlet: " + String.join(", ", resources)
                + ".";
        if (optedIn) {
            return Optional.of(outside + " " + optInKey(mount) + "=true accepts it.");
        }
        throw new IllegalStateException(outside + " Choose one: remove the mount, and Foy serves them behind its"
                + " security, provided an Application subclass declares their @ApplicationPath and the application"
                + " runs on the class path (on the module path no resource is served as a Servlet yet,"
                + " BUG-20261210-123); restrict it to the operations endpoints (" + MOUNT_KEYS + mount
                + ".include-packages=" + String.join(",", OPERATIONS_PACKAGES) + "); set " + RestMode.PROPERTY
                + "=chappe to serve every REST resource on Chappe, without the security of Foy; or set "
                + optInKey(mount) + "=true to serve them on this mount without the security of Foy.");
    }

    /**
     * The notice of a mount that sets the opt-in while the REST resources are not a Servlet of Foy, where it has no
     * effect; empty when the opt-in is not set or the mode is servlet.
     */
    static Optional<String> ignoredOptInNotice(String mount, RestMode mode, boolean optedIn) {
        if (!optedIn || mode == RestMode.SERVLET) {
            return Optional.empty();
        }
        return Optional.of(optInKey(mount) + "=true has no effect: " + RestMode.PROPERTY + " resolves to "
                + mode.name().toLowerCase(Locale.ROOT) + ", and every REST resource is served on Chappe, with no"
                + " Servlet deployment to go around.");
    }

    /** How the messages name a mount: {@code Mount 'api'}. */
    static String mountLabel(String mount) {
        return "Mount '" + mount + "'";
    }

    private static String optInKey(String mount) {
        return MOUNT_KEYS + mount + "." + OUTSIDE_SERVLET_SECURITY;
    }

    /**
     * The names of the annotations declared on {@code c}, from the deployment's index. The request scope filter the
     * Vauban bean provider adds is a provider the index never reads; empty for any other class the index does not
     * know.
     */
    static Optional<Set<String>> annotationsOf(Class<?> c, Function<Class<?>, Optional<Set<String>>> annotations) {
        Optional<Set<String>> known = annotations.apply(c);
        if (known.isPresent() || c != VaubanRequestScopeFilter.class) {
            return known;
        }
        return Optional.of(Set.of(PROVIDER));
    }

    /** Whether {@code pkg} is one of {@code prefixes} or one of their sub-packages. */
    static boolean inPackages(List<String> prefixes, String pkg) {
        for (String p : prefixes) {
            if (pkg.equals(p) || pkg.startsWith(p + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The warning of a mount that scopes its resources by package about the providers of the application it does not
     * serve, which apply to it all the same (BUG-20261204-15); empty when there are none. The providers Vidocq ships,
     * in {@link #VIDOCQ_PROVIDER_PACKAGES}, apply to every mount by design, and are left out.
     */
    static Optional<String> outsideProvidersWarning(String mount, List<Class<?>> providersOutside) {
        List<String> names = providersOutside.stream()
                .filter(c -> !inPackages(VIDOCQ_PROVIDER_PACKAGES, c.getPackageName()))
                .map(Class::getName)
                .toList();
        if (names.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(mountLabel(mount) + " serves the resources of its packages only, but every provider applies"
                + " to it, these ones of other packages too: " + String.join(", ", names)
                + ". Bind a provider with @NameBinding to keep it off resources.");
    }

    /**
     * {@link BeanProvider} decorator that restricts the discovered resource classes to a set of
     * package prefixes, so a single CDI bean index can feed several mounts at different prefixes
     * (e.g. {@code /api} for the application, {@code /health} for MicroProfile Health). Only
     * {@link #getResourceClasses()} is filtered, and only its resources: every {@code @Provider} class stays
     * on every mount, whatever its package, since a provider left out takes its checks with it (Cervantes' JWT
     * filter and {@code @RolesAllowed} feature, BUG-20261204-15). A class that is both, in a package the mount does
     * not serve, stops the start: Cassini cannot keep it as a provider without serving it as a resource. Bean lookup
     * is delegated untouched, the release of a resource made for a request included: without it, Cassini ended no
     * {@code @Dependent} resource of a filtered mount (BUG-20261118-01).
     *
     * <p>It tells a resource from a provider by the annotations the deployment's index read in the class files
     * ({@link VaubanContainer#indexedAnnotationNames}), without reflection, as the Vauban bean provider does. A class
     * the index does not know, but the bean provider's request scope filter, stops the start: taken for a provider, a
     * resource would be served on a mount that leaves its package out (BUG-20261210-122).</p>
     *
     * @param mount       the name of the mount, for the messages
     * @param annotations the names of the annotations declared on a class, empty when the index does not know it
     */
    record PackageScopedBeanProvider(String mount,
                                     BeanProvider delegate,
                                     Function<Class<?>, Optional<Set<String>>> annotations,
                                     List<String> include,
                                     List<String> exclude) implements BeanProvider {

        @Override
        public <T> T getBean(Class<T> type) {
            return delegate.getBean(type);
        }

        @Override
        public <T> RequestInstance<T> getRequestBean(Class<T> type) {
            return delegate.getRequestBean(type);
        }

        @Override
        public Object contextualInstance(Class<?> type, Object bean) {
            return delegate.contextualInstance(type, bean);
        }

        @Override
        public boolean sharedAcrossRequests(Class<?> type) {
            return delegate.sharedAcrossRequests(type);
        }

        /**
         * The resources of the packages the mount serves, and every provider.
         *
         * @throws IllegalStateException when a class that is both a resource and a provider is in a package the mount
         *                               does not serve: Cassini cannot keep the provider and leave the resource out
         */
        @Override
        public Set<Class<?>> getResourceClasses() {
            Set<Class<?>> result = new LinkedHashSet<>();
            for (Class<?> c : delegate.getResourceClasses()) {
                // A provider stays on the mount whatever its package: left out, it takes its checks with it, such as
                // an authentication filter or the @RolesAllowed feature (BUG-20261204-15).
                boolean provider = provider(c);
                boolean served = served(c.getPackageName());
                if (provider && !served && resource(c)) {
                    throw new IllegalStateException(mountLabel(mount) + ": " + c.getName()
                            + " is both a resource (@Path) and a provider (@Provider), in a package the mount does not"
                            + " serve (include-packages=" + include + ", exclude-packages=" + exclude + "). A provider"
                            + " applies to every mount, a resource only to the mounts of its package: split it into a"
                            + " resource class and a provider class.");
                }
                if (provider || served) {
                    result.add(c);
                }
            }
            return result;
        }

        /** The providers of packages the mount does not serve, which apply to it all the same. */
        List<Class<?>> providersOutside() {
            List<Class<?>> outside = new ArrayList<>();
            for (Class<?> c : delegate.getResourceClasses()) {
                if (provider(c) && !served(c.getPackageName())) {
                    outside.add(c);
                }
            }
            return outside;
        }

        /** Whether {@code c} is a provider, from the annotations the deployment's index read in its class file. */
        private boolean provider(Class<?> c) {
            return known(c).contains(PROVIDER);
        }

        /** Whether {@code c} is a resource, from the index. */
        private boolean resource(Class<?> c) {
            return known(c).contains(PATH);
        }

        /**
         * The annotations of {@code c}, from the index; the request scope filter of the Vauban bean provider is a
         * provider.
         *
         * @throws IllegalStateException for any other class the index does not know: whether the mount may serve it
         *                               cannot be told, and a resource taken for a provider would be served on a mount
         *                               that leaves its package out
         */
        private Set<String> known(Class<?> c) {
            return annotationsOf(c, annotations).orElseThrow(() -> new IllegalStateException(mountLabel(mount)
                    + ": the deployment's index does not know " + c.getName() + ", which the bean provider hands"
                    + " as a resource or a provider, so the mount cannot tell whether it serves it (include-packages="
                    + include + ", exclude-packages=" + exclude + "). Make its class file readable by the index, or"
                    + " remove include-packages and exclude-packages from the mount."));
        }

        /**
         * Whether the mount serves a class the {@code Application} lists: a resource, when its package is one the mount
         * serves; any other class, a provider or a feature, always, as on every mount. A class the index does not know
         * stops the start, as {@link #known} says: reading its annotations at run time would be reflection, and taking
         * it for a resource would leave out of the mount a provider the application meant for every request.
         */
        boolean servesListed(Class<?> c) {
            boolean resource = known(c).contains(PATH);
            return !resource || served(c.getPackageName());
        }

        /** Whether the mount serves the resources of {@code pkg}. */
        private boolean served(String pkg) {
            return (include.isEmpty() || inPackages(include, pkg)) && !inPackages(exclude, pkg);
        }
    }
}
