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

import jakarta.ws.rs.Path;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * What serves the REST resources when {@code vidocq.rest.mode} resolves to {@code servlet}: cassini-servlet's
 * initializer registers one Servlet per {@code Application} subclass that carries {@code @ApplicationPath}, and that
 * Servlet creates the application by reflection when it starts.
 *
 * <ul>
 *   <li>Without such an application, nothing serves the resources, while the start went on and said they were served
 *       as a Servlet (BUG-20261211-71): {@link #unserved} words the WARNING.</li>
 *   <li>When the application's module does not export its package to cassini-servlet, the Servlet cannot create it:
 *       it stays unavailable and every request answers 500 (BUG-20261211-72). {@link #notExportedTo} finds them, and
 *       the start stops with {@link #notExportedMessage}.</li>
 * </ul>
 */
final class ServletModeApplications {

    /** The module of cassini-servlet. */
    static final String SERVLET_MODULE = "io.vidocq.cassini.servlet";

    private static final String CHAPPE_MODE = RestMode.PROPERTY + "=chappe";

    private ServletModeApplications() {}

    /**
     * The WARNING for {@code resources} that no application serves.
     *
     * @param applications the {@code Application} subclasses that carry {@code @ApplicationPath}
     * @param resources    the resource and provider classes of the deployment
     * @return the message; empty when there is an application, or no class with a {@code @Path}
     */
    static Optional<String> unserved(Collection<Class<?>> applications, Collection<Class<?>> resources) {
        if (!applications.isEmpty()) {
            return Optional.empty();
        }
        List<String> paths = resources.stream().filter(ServletModeApplications::hasPath).map(Class::getName)
                .sorted().toList();
        if (paths.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(RestMode.PROPERTY + " resolves to servlet (Foy and cassini-servlet are there), but no"
                + " Application subclass carries @ApplicationPath: cassini-servlet registers a Servlet for such a class"
                + " only, so nothing serves the resources " + paths + ". Add a subclass of jakarta.ws.rs.core.Application"
                + " annotated with @ApplicationPath (\"/\" for the root), declare the Servlet in web.xml, or set "
                + CHAPPE_MODE + " to mount them on Chappe.");
    }

    /** Whether {@code type} or one of its interfaces carries {@code @Path}: a resource, not a provider. */
    private static boolean hasPath(Class<?> type) {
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
     * The {@code applications} that cassini-servlet cannot create: those of a named module that neither exports nor
     * opens their package to cassini-servlet. A class of an unnamed module, whose packages are all exported, is never
     * among them.
     *
     * @param servletModule the module of cassini-servlet
     */
    static List<Class<?>> notExportedTo(Collection<Class<?>> applications, Module servletModule) {
        return applications.stream()
                .filter(application -> !application.getModule().isExported(application.getPackageName(),
                        servletModule))
                .toList();
    }

    /**
     * The {@code applications} cassini-servlet cannot create, cassini-servlet being looked up in the layer of each
     * application's module; none when it is not there.
     */
    static List<Class<?>> notExportedToServletModule(Collection<Class<?>> applications) {
        return applications.stream()
                .filter(application -> Optional.ofNullable(application.getModule().getLayer())
                        .flatMap(layer -> layer.findModule(SERVLET_MODULE))
                        .map(servlet -> !notExportedTo(List.of(application), servlet).isEmpty())
                        .orElse(false))
                .toList();
    }

    /** Why the start stops for {@code applications}, with the line of {@code module-info.java} that lets it go on. */
    static String notExportedMessage(Collection<Class<?>> applications) {
        String lines = applications.stream()
                .map(application -> "exports " + application.getPackageName() + " to " + SERVLET_MODULE + ";")
                .distinct().collect(Collectors.joining(" "));
        String names = applications.stream().map(Class::getName).collect(Collectors.joining(", "));
        String module = applications.stream().map(application -> application.getModule().getName())
                .filter(Objects::nonNull).distinct().collect(Collectors.joining(", "));
        return "cassini-servlet cannot create the REST application " + names + ": module " + module
                + " does not export its package to " + SERVLET_MODULE + ", and its Servlet would answer 500 to every"
                + " request. Add to module-info.java: " + lines + " (an opens works too), or set " + CHAPPE_MODE
                + " to mount the resources on Chappe.";
    }
}
