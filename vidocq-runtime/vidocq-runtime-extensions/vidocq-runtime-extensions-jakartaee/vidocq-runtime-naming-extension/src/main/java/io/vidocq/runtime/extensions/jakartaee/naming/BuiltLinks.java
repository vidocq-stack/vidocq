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
package io.vidocq.runtime.extensions.jakartaee.naming;

import io.vidocq.jakartaee.vauban.naming.JndiName;

import javax.naming.InvalidNameException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The links between {@code java:} names that the build wrote: the name of a {@code @DataSourceDefinition}, such as
 * {@code java:app/jdbc/orders}, to the name of its pool, {@code java:comp/env/jdbc/orders}, which {@link PoolNames}
 * answers through the transactions of the application. Such a name is its pool, whatever another declaration makes of
 * the name of that pool. The {@code <data-source>}s of the web descriptors join them at start
 * ({@link DescriptorEnvironment#pools}). Such a link is no link of {@link ConfiguredNames}, which could then loop or
 * lead to another pool.
 */
final class BuiltLinks {

    /** Written by the processor of the named data sources of the pool extension: one {@code <name>=<target>} each. */
    private static final String LINKS = "META-INF/vidocq/jndi-links.properties";

    /** Name to pool name; published by {@link NamingExtension#configure}. */
    private static final AtomicReference<Map<String, String>> PUBLISHED = new AtomicReference<>(Map.of());

    private BuiltLinks() {
    }

    /** Publishes the links the next container answers. */
    static void declare(Map<String, String> links) {
        PUBLISHED.set(Map.copyOf(links));
    }

    /** The linked names. */
    static Set<String> names() {
        return PUBLISHED.get().keySet();
    }

    /** The name of the pool the build links this name to, if it does. */
    static Optional<JndiName> poolOf(JndiName name) {
        String pool = PUBLISHED.get().get(name.toString());
        try {
            return pool == null ? Optional.empty() : Optional.of(JndiName.parse(pool));
        } catch (InvalidNameException _) {
            return Optional.empty();
        }
    }

    /**
     * The links of every module {@code loader} sees.
     *
     * @throws IllegalStateException when they cannot be read, or give one name two targets
     */
    static Map<String, String> read(ClassLoader loader) {
        Map<String, String> links = new TreeMap<>();
        if (loader == null) {
            return links;
        }
        try {
            for (URL list : Collections.list(loader.getResources(LINKS))) {
                Properties lines = new Properties();
                URLConnection connection = list.openConnection();
                // A cached connection keeps the jar of a deployment open after a dev reload.
                connection.setUseCaches(false);
                try (InputStream in = connection.getInputStream()) {
                    lines.load(in);
                }
                lines.stringPropertyNames().forEach(name -> add(name, lines.getProperty(name), links));
            }
        } catch (IOException e) {
            throw new IllegalStateException("The names the build links cannot be read from " + LINKS, e);
        }
        return links;
    }

    private static void add(String name, String target, Map<String, String> links) {
        String other = links.putIfAbsent(name, target);
        if (other != null && !other.equals(target)) {
            throw new IllegalStateException("Two modules of the application give " + name + " two targets, " + other
                    + " and " + target);
        }
    }

    /** The built links no other declaration replaces: {@code vidocq.properties} wins, then the descriptors. */
    static Map<String, String> under(Map<String, String> built, Map<String, String> declared,
                                     DescriptorEnvironment descriptors) {
        Map<String, String> links = new TreeMap<>(built);
        links.keySet().removeIf(name -> declared.containsKey(name) || descriptors.answers(name));
        return links;
    }
}
