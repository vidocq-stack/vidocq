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
package io.vidocq.runtime.extensions.jakartaee.core.cassini;

import io.vidocq.cassini.cdi.vauban.VaubanBeanProvider;
import io.vidocq.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.cassini.spi.bean.BeanProvider;
import io.vidocq.cassini.spi.http.CassiniStack;
import io.vidocq.chappe.api.Handler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.ChainableHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountOrder;
import io.vidocq.runtime.extensions.jakartaee.core.cassini.live.RestMount;
import io.vidocq.runtime.extensions.jakartaee.core.cassini.live.RestMounts;
import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ext.Provider;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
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
 * # @Provider applies to every mount, whatever its package:
 * vidocq.http.mount.<name>.include-packages = io.vidocq.runtime.extensions.microprofile.knock
 * vidocq.http.mount.<name>.exclude-packages = io.vidocq.runtime.extensions.microprofile.knock
 * # Lets e.g. MicroProfile Health mount at /health while the app REST stays at /api.
 * }</pre>
 */
public final class CassiniMountHandlerProvider implements MountHandlerProvider {

    private static final System.Logger LOG = System.getLogger(CassiniMountHandlerProvider.class.getName());

    /** The prefix of the classes of Vidocq: the runtime, its extensions and the bricks. */
    private static final String VIDOCQ_PACKAGES = "io.vidocq.";

    @Override
    public String type() {
        return "restful";
    }

    @Override
    public Handler create(MountConfig cfg) {
        VaubanContainer container = cfg.extensionContext().container();
        BeanProvider base = new VaubanBeanProvider(container);

        List<String> include = cfg.properties("include-packages", String.class);
        List<String> exclude = cfg.properties("exclude-packages", String.class);
        BeanProvider beanProvider = base;
        if (!include.isEmpty() || !exclude.isEmpty()) {
            var scoped = new PackageScopedBeanProvider(cfg.name(), base, container::indexedAnnotationNames, include,
                    exclude);
            outsideProvidersWarning(cfg.name(), scoped.providersOutside())
                    .ifPresent(warning -> LOG.log(System.Logger.Level.WARNING, warning));
            beanProvider = scoped;
        }

        CassiniStack stack = CassiniStack.builder()
                .beanProvider(beanProvider)
                .build();
        // Chappe strips the prefix unless strip-prefix=false (ChappeMountConfigExtension reads the same key).
        boolean stripPrefix = cfg.property("strip-prefix", Boolean.class, true);
        RestMounts.register(RestMount.of(cfg.name(), cfg.listener(), cfg.prefix(), stripPrefix,
                beanProvider.getResourceClasses(), stack.routes(), stack.statistics().orElse(null)));
        ChappeHttpAdapter adapter = CassiniExtension.adapter(stack, cfg.extensionContext().container());
        // Shares its prefix (vidocq#802): a path no resource matches goes to the next mount of the prefix.
        return ChainableHandler.of(adapter, adapter::serves);
    }

    @Override
    public int order() {
        return MountOrder.RESTFUL;
    }

    /**
     * The warning of a mount that scopes its resources by package about the providers of the application it does not
     * serve, which apply to it all the same (BUG-20261204-15); empty when there are none. The providers of Vidocq, in
     * {@code io.vidocq}, apply to every mount by design, and are left out.
     */
    static Optional<String> outsideProvidersWarning(String mount, List<Class<?>> providersOutside) {
        List<String> names = providersOutside.stream()
                .map(Class::getName)
                .filter(name -> !name.startsWith(VIDOCQ_PACKAGES))
                .toList();
        if (names.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Mount '" + mount + "' serves the resources of its packages only, but every provider applies"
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
     * ({@link VaubanContainer#indexedAnnotationNames}), without reflection, as the Vauban bean provider does.</p>
     *
     * @param mount       the name of the mount, for the messages
     * @param annotations the names of the annotations declared on a class, empty when the index does not know it
     */
    record PackageScopedBeanProvider(String mount,
                                     BeanProvider delegate,
                                     Function<Class<?>, Optional<Set<String>>> annotations,
                                     List<String> include,
                                     List<String> exclude) implements BeanProvider {

        private static final String PATH = Path.class.getName();
        private static final String PROVIDER = Provider.class.getName();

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
                    throw new IllegalStateException("Mount '" + mount + "': " + c.getName()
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

        /**
         * Whether {@code c} is a provider, from the annotations the deployment's index read in its class file. A class
         * the index does not know counts as one, so that it stays on every mount: the bean provider adds such a class,
         * its request scope filter, which is a provider.
         */
        private boolean provider(Class<?> c) {
            return annotations.apply(c).map(names -> names.contains(PROVIDER)).orElse(true);
        }

        /** Whether {@code c} is a resource, from the index; a class the index does not know is not one. */
        private boolean resource(Class<?> c) {
            return annotations.apply(c).map(names -> names.contains(PATH)).orElse(false);
        }

        /** Whether the mount serves the resources of {@code pkg}. */
        private boolean served(String pkg) {
            return (include.isEmpty() || anyMatches(include, pkg)) && !anyMatches(exclude, pkg);
        }

        private static boolean anyMatches(List<String> prefixes, String pkg) {
            for (String p : prefixes) {
                if (pkg.equals(p) || pkg.startsWith(p + ".")) {
                    return true;
                }
            }
            return false;
        }
    }
}
