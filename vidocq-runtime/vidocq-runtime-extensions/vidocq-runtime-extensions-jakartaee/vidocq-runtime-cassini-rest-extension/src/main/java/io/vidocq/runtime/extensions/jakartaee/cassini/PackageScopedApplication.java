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

import jakarta.ws.rs.core.Application;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The {@link Application} of a mount scoped by {@code include-packages} or {@code exclude-packages}: what it lists,
 * less the resources the mount does not serve. The package scope of a mount is a decorator of its bean provider; the
 * stack serves every class and singleton the {@code Application} lists as well, so without this view a scoped mount,
 * meant for the operations endpoints, answered the resources of the application too.
 *
 * <p>Providers, features and the other classes that are no resource stay, as they do on every mount; the properties
 * are the delegate's.</p>
 */
@SuppressWarnings({"deprecation", "java:S1874"}) // getSingletons, deprecated, is still how an Application lists
final class PackageScopedApplication extends Application {

    private final Application delegate;
    private final Predicate<Class<?>> served;

    /**
     * @param delegate the {@code Application} the deployment declares
     * @param served   whether the mount serves a class the {@code Application} lists: a provider always, a resource
     *                 when its package is one the mount serves
     */
    PackageScopedApplication(Application delegate, Predicate<Class<?>> served) {
        this.delegate = delegate;
        this.served = served;
    }

    @Override
    public Set<Class<?>> getClasses() {
        Set<Class<?>> classes = delegate.getClasses();
        if (classes == null) {
            return Set.of();
        }
        Set<Class<?>> kept = new LinkedHashSet<>();
        for (Class<?> c : classes) {
            if (served.test(c)) kept.add(c);
        }
        return kept;
    }

    @Override
    public Set<Object> getSingletons() {
        Set<Object> singletons = delegate.getSingletons();
        if (singletons == null) {
            return Set.of();
        }
        Set<Object> kept = new LinkedHashSet<>();
        for (Object singleton : singletons) {
            if (served.test(singleton.getClass())) kept.add(singleton);
        }
        return kept;
    }

    @Override
    public Map<String, Object> getProperties() {
        return delegate.getProperties();
    }
}
