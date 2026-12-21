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
package io.vidocq.runtime.maven;

import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Finds the descriptor of a module among the jars of a project's dependencies (or the exploded classes of a module of the reactor), so that a {@code requires} an
 * extension re-exports with {@code requires transitive} counts for the application (Vidocq/vidocq#1241). A file
 * that is not a readable module is skipped: it re-exports nothing.
 */
final class ProjectModuleFinder {

    private ProjectModuleFinder() {
    }

    /** @return the descriptor of a module by name, empty when no jar holds it */
    static Function<String, Optional<ModuleDescriptor>> of(Collection<Path> jars) {
        Map<String, ModuleDescriptor> byName = new HashMap<>();
        for (Path jar : jars) {
            if (!Files.exists(jar)) {
                continue;
            }
            try {
                for (ModuleReference reference : ModuleFinder.of(jar).findAll()) {
                    byName.putIfAbsent(reference.descriptor().name(), reference.descriptor());
                }
            } catch (FindException _) {
                // not a module: nothing to re-export
            }
        }
        return name -> Optional.ofNullable(byName.get(name));
    }
}
