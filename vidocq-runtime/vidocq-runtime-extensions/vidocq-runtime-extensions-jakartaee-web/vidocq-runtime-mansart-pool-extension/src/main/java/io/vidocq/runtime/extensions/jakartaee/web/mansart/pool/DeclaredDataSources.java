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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * The names of the datasources the application declared when it was built, with {@link VidocqDataSources} or in its
 * {@code vidocq.properties}: {@code vidocq-runtime-mansart-pool-datasources-codegen} lists them in each module it
 * compiles. The names of the configuration keys are not enough: an environment variable is listed under its own name,
 * {@code VIDOCQ_POOL_AUDIT_URL}, which does not say the name of the pool, when {@code audit}, {@code Audit} and
 * {@code AUDIT} are three of them (BUG-20261204-53).
 */
final class DeclaredDataSources {

    private static final System.Logger LOG = System.getLogger(DeclaredDataSources.class.getName());

    /** Written by {@code VidocqDataSourcesProcessor}: one name per line. */
    private static final String NAMES_LIST = "META-INF/vidocq/datasources.list";

    private DeclaredDataSources() {
    }

    /** The names every module {@code loader} sees declares, in name order. A list that cannot be read is reported. */
    static Set<String> names(ClassLoader loader) {
        Set<String> names = new TreeSet<>();
        try {
            for (URL list : Collections.list(loader.getResources(NAMES_LIST))) {
                read(list, names);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "The named datasources of the application cannot be read from "
                    + NAMES_LIST + ": a pool whose URL is in an environment variable only may be missing", e);
        }
        return names;
    }

    private static void read(URL list, Set<String> names) throws IOException {
        URLConnection connection = list.openConnection();
        // A cached connection keeps the jar of a deployment open after a dev reload.
        connection.setUseCaches(false);
        try (var lines = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
            lines.lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .forEach(names::add);
        }
    }
}
