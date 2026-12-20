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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/** The scripts of an application, in memory, changed between runs as a developer adds one. */
final class Scripts {

    static final String DIRECTORY = "db/migration";

    private final Map<String, String> files = new TreeMap<>();

    /** Adds or replaces the script {@code name}, such as {@code V1__init.sql}, under the default location. */
    Scripts put(String name, String text) {
        files.put(DIRECTORY + "/" + name, text);
        return this;
    }

    Scripts remove(String name) {
        files.remove(DIRECTORY + "/" + name);
        return this;
    }

    /** What an application layer lists: the files under a directory, as resource names. */
    Function<String, List<String>> lister() {
        return directory -> files.keySet().stream().filter(name -> name.startsWith(directory + "/")).toList();
    }

    /** The script {@code name}, as the migrator reads it. */
    Script script(String name) {
        return Script.parse(name, files.get(DIRECTORY + "/" + name)).orElseThrow();
    }

    ClassLoader loader() {
        return new ServingLoader(files);
    }
}
