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
package io.vidocq.runtime.extensions.jakartaee.web.naming;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * The links between {@code java:} names that the build wrote: the name of a {@code @DataSourceDefinition}, such as
 * {@code java:app/jdbc/orders}, to the name of its pool, {@code java:comp/env/jdbc/orders}, which {@link PoolNames}
 * answers through the transactions of the application.
 */
final class BuiltLinks {

    /** Written by the processor of the named data sources of the pool extension: one {@code <name>=<target>} each. */
    private static final String LINKS = "META-INF/vidocq/jndi-links.properties";

    private BuiltLinks() {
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

    /** The declared names with the built ones under them: {@code vidocq.properties} wins, then the descriptors. */
    static Map<String, String> under(Map<String, String> built, Map<String, String> declared,
                                     DescriptorEnvironment descriptors) {
        Map<String, String> names = new TreeMap<>(built);
        names.keySet().removeIf(descriptors::answers);
        names.putAll(declared);
        return names;
    }
}
