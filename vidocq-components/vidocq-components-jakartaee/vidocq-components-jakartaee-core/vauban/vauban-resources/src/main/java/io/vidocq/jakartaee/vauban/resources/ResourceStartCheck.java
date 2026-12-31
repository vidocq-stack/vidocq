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
package io.vidocq.jakartaee.vauban.resources;

import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.inject.spi.EventContext;
import java.util.ArrayList;
import java.util.List;
import javax.naming.InitialContext;
import javax.naming.NamingException;

/**
 * Checks, when the application starts, that every {@code java:} name a {@code @Resource} site of the deployment
 * denotes is bound, and that the resource it answers is a {@code type()} the annotation declares — and fails the
 * start with one {@link DeploymentException} listing every problem, as an unsatisfied injection point would.
 * A name nothing binds is a problem only in the {@link ResourceUnbound.Policy#FAIL fail} policy: in
 * {@link ResourceUnbound.Policy#NULL null} mode it injects {@code null} instead. A broken naming table and a
 * {@code type()} mismatch fail in both modes.
 *
 * <p>{@link ResourcesExtension} registers this class as a synthetic observer of {@link Startup}, with what it
 * collected as parallel {@code String[]} parameters: the names, the sites that denote them, and the declared
 * types. The extension reads no configuration, so the check runs against the environment the application starts
 * with, whether or not the container runs the extension again then.
 *
 * <p>The type check walks the hierarchy of the looked-up object by name: no class is loaded by name, no
 * reflective API is called.
 */
public final class ResourceStartCheck implements SyntheticObserver<Startup> {

    /** The names to look up. */
    public static final String NAMES = "names";

    /** The sites that denote them, for the messages. */
    public static final String SITES = "sites";

    /** The {@code type()} each site declares, empty when it declares none. */
    public static final String TYPES = "types";

    /** After the container's own checks, before the application's observers. */
    public static final int PRIORITY = 0;

    @Override
    public void observe(EventContext<Startup> event, Parameters params) {
        ResourceUnbound.Policy policy = policy();
        String[] names = params.get(NAMES, String[].class, new String[0]);
        String[] sites = params.get(SITES, String[].class, new String[0]);
        String[] types = params.get(TYPES, String[].class, new String[0]);
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            check(names[i], i < sites.length ? sites[i] : "?", i < types.length ? types[i] : "", policy, problems);
        }
        if (!problems.isEmpty()) {
            throw new DeploymentException("@Resource names that do not resolve: " + String.join("; ", problems));
        }
    }

    /** The policy in force, refused with a {@link DeploymentException} when the property names no policy. */
    private static ResourceUnbound.Policy policy() {
        try {
            return ResourceUnbound.policy();
        } catch (IllegalArgumentException bad) {
            throw new DeploymentException("Bad " + ResourceUnbound.PROPERTY + ": " + bad.getMessage(), bad);
        }
    }

    /** What one name denotes: a problem when it must resolve and does not, or answers the wrong type. */
    @SuppressWarnings("BanJNDI") // Vidocq's own java: naming, which deserializes nothing
    private static void check(String name, String site, String type, ResourceUnbound.Policy policy,
                              List<String> problems) {
        try {
            Object resource = new InitialContext().lookup(name);
            if (!type.isEmpty() && !isNamed(type, resource)) {
                problems.add(name + " (" + site + ") answers a " + resource.getClass().getName()
                        + ", not the declared " + type);
            }
        } catch (NamingException unbound) {
            // In null mode an unbound name injects null: no problem. A broken naming table fails in both modes.
            if (policy == ResourceUnbound.Policy.FAIL) {
                problems.add(name + " (" + site + "): " + unbound.getMessage());
            }
        } catch (RuntimeException broken) {
            problems.add(name + " (" + site + "): " + broken.getMessage());
        }
    }

    /**
     * Whether the hierarchy of {@code resource} holds a type named {@code typeName}: the superclass chain and the
     * interfaces, walked by name.
     */
    static boolean isNamed(String typeName, Object resource) {
        for (Class<?> type = resource.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(typeName) || namesInterface(type, typeName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean namesInterface(Class<?> type, String typeName) {
        for (Class<?> iface : type.getInterfaces()) {
            if (iface.getName().equals(typeName) || namesInterface(iface, typeName)) {
                return true;
            }
        }
        return false;
    }
}
