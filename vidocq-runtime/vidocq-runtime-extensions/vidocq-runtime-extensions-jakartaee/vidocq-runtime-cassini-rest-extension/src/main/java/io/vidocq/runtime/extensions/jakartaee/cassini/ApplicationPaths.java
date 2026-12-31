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

import io.vidocq.jakartaee.cassini.spi.gen.ApplicationDescriptor;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;

/**
 * The {@code @ApplicationPath} REST is mounted on. The descriptors {@code cassini-processor} generates
 * come first: they need no bean, and an {@code Application} without a scope is no bean under
 * {@code annotated} discovery (Vidocq/vidocq#219). The {@code Application} beans remain the source for
 * classes compiled without the processor.
 */
final class ApplicationPaths {

    private static final System.Logger LOG = System.getLogger(ApplicationPaths.class.getName());

    private ApplicationPaths() {}

    /** The descriptors {@code loader} sees, then the beans of {@code beanManager}. */
    static String resolve(ClassLoader loader, BeanManager beanManager) {
        List<ApplicationDescriptor> descriptors = new ArrayList<>();
        ServiceLoader.load(ApplicationDescriptor.class, loader).forEach(descriptors::add);
        return resolve(descriptors, beanManager);
    }

    /**
     * The {@code Application} subclasses that carry {@code @ApplicationPath}: those of the descriptors {@code loader}
     * sees and the beans of {@code beanManager}, by class name.
     */
    static List<Class<?>> applications(ClassLoader loader, BeanManager beanManager) {
        List<ApplicationDescriptor> descriptors = new ArrayList<>();
        ServiceLoader.load(ApplicationDescriptor.class, loader).forEach(descriptors::add);
        return applications(descriptors, beanManager);
    }

    /** As {@link #applications(ClassLoader, BeanManager)}, from {@code descriptors}. */
    static List<Class<?>> applications(List<ApplicationDescriptor> descriptors, BeanManager beanManager) {
        Set<Class<?>> found = new TreeSet<>(Comparator.comparing(Class::getName));
        descriptors.forEach(descriptor -> found.add(descriptor.applicationClass()));
        if (beanManager != null) {
            for (Bean<?> bean : beanManager.getBeans(Object.class, Any.Literal.INSTANCE)) {
                Class<?> beanClass = bean.getBeanClass();
                if (beanClass != null && Application.class.isAssignableFrom(beanClass)
                        && beanClass.isAnnotationPresent(ApplicationPath.class)) {
                    found.add(beanClass);
                }
            }
        }
        return List.copyOf(found);
    }

    /**
     * Whether {@code type} or one of its interfaces carries {@code @Path}: a resource, not a provider. Read from the
     * loaded class, as the {@code Application} beans above are, for the WARNING of {@link ServletModeApplications}.
     */
    static boolean hasPath(Class<?> type) {
        if (type.isAnnotationPresent(Path.class)) {
            return true;
        }
        for (Class<?> implemented : type.getInterfaces()) {
            if (implemented.isAnnotationPresent(Path.class)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the normalized path ({@code /api}), or {@code null} for the root or when no
     *         {@code Application} declares one; with several, the first by class name
     */
    static String resolve(List<ApplicationDescriptor> descriptors, BeanManager beanManager) {
        List<ApplicationDescriptor> sorted = sorted(descriptors);
        if (!sorted.isEmpty()) {
            ApplicationDescriptor first = sorted.getFirst();
            if (sorted.size() > 1) {
                LOG.log(System.Logger.Level.WARNING, "{0} Application classes declare an @ApplicationPath; "
                        + "mounting the one of {1}", sorted.size(), first.applicationClass().getName());
            }
            return normalize(first.applicationPath(), first.applicationClass());
        }
        Class<?> bean = firstApplicationBean(beanManager);
        return bean == null ? null : normalize(bean.getAnnotation(ApplicationPath.class).value(), bean);
    }

    /** The {@code Application} the automatic mount serves, as {@link #mountedApplication(List, BeanManager)}. */
    static Application mountedApplication(ClassLoader loader, BeanManager beanManager) {
        List<ApplicationDescriptor> descriptors = new ArrayList<>();
        ServiceLoader.load(ApplicationDescriptor.class, loader).forEach(descriptors::add);
        return mountedApplication(descriptors, beanManager);
    }

    /**
     * The {@code Application} the automatic Chappe mount serves, the one whose {@code @ApplicationPath}
     * {@link #resolve} gives: made by its generated descriptor, else the bean of its class. The stack then serves
     * what it lists, its providers and its features (Jakarta REST 4.0 §2.3.2); it was built from the beans alone, so
     * that a filter the {@code Application} listed did not run (vidocq-security-scans#101). One mount serves one
     * {@code Application}: with several, the start stops when one of them lists classes or singletons, which the
     * mount would ignore, or which would leave the resources of the others out.
     *
     * @return the application; {@code null} when no class carries {@code @ApplicationPath}
     * @throws IllegalStateException when an application cannot be made, or when several are there and one lists
     */
    static Application mountedApplication(List<ApplicationDescriptor> descriptors, BeanManager beanManager) {
        List<ApplicationDescriptor> sorted = sorted(descriptors);
        Class<?> mounted = sorted.isEmpty() ? firstApplicationBean(beanManager) : sorted.getFirst().applicationClass();
        if (mounted == null) return null;
        Map<Class<?>, ApplicationDescriptor> byClass = new HashMap<>();
        sorted.forEach(descriptor -> byClass.putIfAbsent(descriptor.applicationClass(), descriptor));
        List<Class<?>> all = applications(sorted, beanManager);
        Application application = null;
        List<String> listing = new ArrayList<>();
        for (Class<?> type : all) {
            Application made = make(type, byClass.get(type), beanManager);
            if (type == mounted) application = made;
            if (lists(made)) listing.add(type.getName());
        }
        if (all.size() > 1 && !listing.isEmpty()) {
            throw new IllegalStateException(all.size() + " Application classes declare an @ApplicationPath, and "
                    + listing + " list classes or singletons: on Chappe one mount serves one Application ("
                    + mounted.getName() + ", the first by class name), which would ignore what the others list or"
                    + " leave their resources out. Keep one Application, or serve each as a Servlet of Foy with"
                    + " cassini-servlet (" + RestMode.PROPERTY + "=servlet).");
        }
        return application;
    }

    /** Whether {@code application} lists classes or singletons: the resources it serves are then those alone. */
    @SuppressWarnings({"deprecation", "java:S1874"}) // getSingletons, deprecated, is still how an Application lists
    static boolean lists(Application application) {
        if (application == null) return false;
        Set<Class<?>> classes = application.getClasses();
        Set<Object> singletons = application.getSingletons();
        return (classes != null && !classes.isEmpty()) || (singletons != null && !singletons.isEmpty());
    }

    /** {@code type} made by its descriptor, else its bean; fails when neither can. */
    private static Application make(Class<?> type, ApplicationDescriptor descriptor, BeanManager beanManager) {
        Application made = descriptor == null ? null : descriptor.newApplication();
        if (made == null) made = bean(type, beanManager);
        if (made == null) {
            throw new IllegalStateException("The Application " + type.getName() + " cannot be made, so what it lists"
                    + " cannot be read: give it a constructor without arguments that is not private and compile it"
                    + " with cassini-processor, or make it a bean (@ApplicationScoped).");
        }
        return made;
    }

    /** The bean of {@code type}, or {@code null} when it is none. */
    private static Application bean(Class<?> type, BeanManager beanManager) {
        if (beanManager == null) return null;
        Set<Bean<?>> beans = beanManager.getBeans(type);
        if (beans.isEmpty()) return null;
        Bean<?> bean = beanManager.resolve(beans);
        return (Application) beanManager.getReference(bean, type, beanManager.createCreationalContext(bean));
    }

    private static List<ApplicationDescriptor> sorted(List<ApplicationDescriptor> descriptors) {
        return descriptors.stream().sorted(Comparator.comparing(d -> d.applicationClass().getName())).toList();
    }

    /** The first {@code Application} bean that carries {@code @ApplicationPath}, or {@code null}. */
    private static Class<?> firstApplicationBean(BeanManager beanManager) {
        if (beanManager == null) return null;
        for (Bean<?> bean : beanManager.getBeans(Object.class, Any.Literal.INSTANCE)) {
            Class<?> beanClass = bean.getBeanClass();
            if (beanClass != null && Application.class.isAssignableFrom(beanClass)
                    && beanClass.isAnnotationPresent(ApplicationPath.class)) {
                return beanClass;
            }
        }
        return null;
    }

    private static String normalize(String value, Class<?> source) {
        if (value == null || value.isBlank() || "/".equals(value)) return null;
        String normalized = value.startsWith("/") ? value : "/" + value;
        if (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        if (normalized.isEmpty()) return null;
        LOG.log(System.Logger.Level.INFO, "Mounting at @ApplicationPath {0} from {1}", normalized, source.getName());
        return normalized;
    }
}
