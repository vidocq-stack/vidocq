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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * The {@code Feature} and {@code DynamicFeature} service providers of a deployment (Jakarta REST 4.0 §4.1.2): those
 * {@link ServiceLoader} finds through the context class loader, the class loader of the application a host deploys,
 * then through the class loader of the API. An {@code Application} whose properties set
 * {@value #LOAD_SERVICES} to {@code false} turns them off. A provider constrained to the client
 * ({@code @ConstrainedTo(CLIENT)}) is no provider of the server: it is left out, unmade. The builder loaded none, so
 * that a feature an application ships in {@code META-INF/services} never ran (BUG-20261218-05).
 */
final class FeatureServices {

    /** The {@code Application} property that turns the service providers off when {@code false} (§4.1.2). */
    static final String LOAD_SERVICES = "jakarta.ws.rs.loadServices";

    private FeatureServices() {
    }

    /** Whether the service providers are loaded, for an {@code Application} of {@code properties} (may be null). */
    static boolean enabled(Map<String, Object> properties) {
        Object value = properties == null ? null : properties.get(LOAD_SERVICES);
        return !(Boolean.FALSE.equals(value) || (value instanceof String text && "false".equalsIgnoreCase(text)));
    }

    /**
     * The service providers of {@code service} that apply to the server, one per class, in the order §4.1.2 names: the
     * context class loader's, then the API's. One that cannot be loaded or made stops the build, as a provider the
     * application lists does: left out, a feature meant as a check would leave the application open.
     */
    static <T> List<T> load(Class<T> service) {
        Map<Class<?>, T> found = new LinkedHashMap<>();
        collect(found, service, ServiceLoader.load(service));
        collect(found, service, ServiceLoader.load(service, service.getClassLoader()));
        return List.copyOf(found.values());
    }

    private static <T> void collect(Map<Class<?>, T> found, Class<T> service, ServiceLoader<T> loader) {
        try {
            for (ServiceLoader.Provider<T> provider : loader.stream().toList()) {
                Class<? extends T> type = provider.type();
                if (!found.containsKey(type) && !MessageBodyRegistry.clientOnly(type)) found.put(type, provider.get());
            }
        } catch (ServiceConfigurationError e) {
            throw new IllegalStateException("A " + service.getName() + " service provider cannot be loaded while the"
                    + " REST application is built: " + e.getMessage(), e);
        }
    }
}
