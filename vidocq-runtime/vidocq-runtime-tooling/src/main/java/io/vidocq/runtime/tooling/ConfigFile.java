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

import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Locates the {@code vidocq.properties} of a project: the one the application reads, which Maven copies from
 * {@code src/main/resources} into its module. Pure path logic so it is unit-testable; the actual read/write lives in the
 * command runner.
 */
public final class ConfigFile {

    private static final String FILE_NAME = "vidocq.properties";

    private ConfigFile() {}

    /** Where the configuration file of {@code projectDir} is, or goes when there is none yet. */
    public static Path target(Path projectDir) {
        return projectDir.resolve("src/main/resources").resolve(FILE_NAME);
    }

    /** The configuration file of {@code projectDir}, when {@code exists} finds it. */
    public static Optional<Path> locate(Path projectDir, Predicate<Path> exists) {
        return Optional.of(target(projectDir)).filter(exists);
    }

    /**
     * The {@code vidocq.properties} at the root of {@code projectDir}, when {@code exists} finds one. Nothing reads it;
     * {@code vidocq config set} wrote it there until 0.5 (BUG-20261205-21).
     */
    public static Optional<Path> unread(Path projectDir, Predicate<Path> exists) {
        return Optional.of(projectDir.resolve(FILE_NAME)).filter(exists);
    }
}
