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
package io.vidocq.runtime.tooling;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Where the Maven wrapper of a project may be: in the project directory, or in a directory above it that is itself
 * a project (the top of the reactor). Never in a directory above that, which another user may own.
 */
public final class MavenWrapper {

    private MavenWrapper() {}

    /**
     * The directories of the project of {@code start}, nearest first: {@code start}, then each parent as long as it
     * holds a {@code pom.xml}.
     */
    public static List<Path> roots(Path start) {
        List<Path> roots = new ArrayList<>();
        Path dir = start.toAbsolutePath().normalize();
        roots.add(dir);
        for (Path parent = dir.getParent(); parent != null && Files.isRegularFile(parent.resolve("pom.xml"));
                parent = parent.getParent()) {
            roots.add(parent);
        }
        return roots;
    }

    /** The first file called {@code wrapperName} in {@link #roots(Path)}, or {@code null}. */
    public static Path find(Path start, String wrapperName) {
        for (Path dir : roots(start)) {
            Path candidate = dir.resolve(wrapperName);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
