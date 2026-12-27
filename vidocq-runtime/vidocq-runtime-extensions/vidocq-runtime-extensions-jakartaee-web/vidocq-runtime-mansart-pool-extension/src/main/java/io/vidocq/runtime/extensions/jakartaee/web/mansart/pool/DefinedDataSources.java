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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * The {@code @DataSourceDefinition}s of the application, which {@code vidocq-runtime-mansart-pool-datasources-codegen}
 * writes in each module it compiles: the start reads no annotation.
 */
final class DefinedDataSources {

    private static final System.Logger LOG = System.getLogger(DefinedDataSources.class.getName());

    /** Written by {@code VidocqDataSourcesProcessor}: {@code <n>.name}, {@code <n>.url}, {@code <n>.property.<key>}. */
    private static final String DEFINITIONS = "META-INF/vidocq/datasource-definitions.properties";
    private static final String NAME = "name";
    private static final String PROPERTY = "property.";

    private DefinedDataSources() {
    }

    /**
     * The definitions of every module {@code loader} sees, by the name of their pool. A list that cannot be read is
     * reported.
     *
     * @throws IllegalStateException when two different definitions are of one pool
     */
    static Map<String, PoolDefinition> read(ClassLoader loader) {
        Map<String, PoolDefinition> byPool = new TreeMap<>();
        try {
            for (URL list : Collections.list(loader.getResources(DEFINITIONS))) {
                read(list).forEach(definition -> add(definition, byPool));
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "The @DataSourceDefinition data sources of the application cannot be"
                    + " read from " + DEFINITIONS + ": their pools may be missing", e);
        }
        return byPool;
    }

    private static void add(PoolDefinition definition, Map<String, PoolDefinition> byPool) {
        PoolDefinition other = byPool.putIfAbsent(definition.pool(), definition);
        // The same one: a module that is in two layers.
        if (other != null && !other.equals(definition)) {
            throw new IllegalStateException("Two @DataSourceDefinition of the application, " + other.name() + " and "
                    + definition.name() + ", are different and both the pool " + definition.pool()
                    + ": rename or remove one of them");
        }
    }

    private static Iterable<PoolDefinition> read(URL list) throws IOException {
        Properties lines = new Properties();
        URLConnection connection = list.openConnection();
        // A cached connection keeps the jar of a deployment open after a dev reload.
        connection.setUseCaches(false);
        try (InputStream in = connection.getInputStream()) {
            lines.load(in);
        }
        Map<String, Map<String, String>> values = new TreeMap<>();
        Map<String, Map<String, String>> properties = new HashMap<>();
        for (String key : lines.stringPropertyNames()) {
            int dot = key.indexOf('.');
            String number = key.substring(0, dot);
            String member = key.substring(dot + 1);
            if (member.startsWith(PROPERTY)) {
                properties.computeIfAbsent(number, _ -> new HashMap<>())
                        .put(member.substring(PROPERTY.length()), lines.getProperty(key));
            } else {
                values.computeIfAbsent(number, _ -> new HashMap<>()).put(member, lines.getProperty(key));
            }
        }
        return values.entrySet().stream().map(definition -> PoolDefinition.of(definition.getValue().get(NAME),
                definition.getValue(), properties.getOrDefault(definition.getKey(), Map.of()))).toList();
    }
}
