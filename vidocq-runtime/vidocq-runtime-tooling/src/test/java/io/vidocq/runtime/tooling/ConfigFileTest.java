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

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConfigFileTest {

    private static final Path ROOT = Path.of("/project");

    private static final Path READ = ROOT.resolve("src/main/resources/vidocq.properties");

    /** Maven copies {@code src/main/resources} into the module; a file at the root reaches no application. */
    @Test
    void theFileOfAProjectIsTheOneInItsResources() {
        Set<Path> existing = Set.of(ROOT.resolve("vidocq.properties"), READ);

        assertEquals(READ, ConfigFile.target(ROOT));
        assertEquals(Optional.of(READ), ConfigFile.locate(ROOT, existing::contains));
        assertEquals(Optional.of(ROOT.resolve("vidocq.properties")), ConfigFile.unread(ROOT, existing::contains));
    }

    @Test
    void aFileAtTheRootIsNotTheFileOfTheProject() {
        Set<Path> existing = Set.of(ROOT.resolve("vidocq.properties"));

        assertEquals(Optional.empty(), ConfigFile.locate(ROOT, existing::contains));
    }

    @Test
    void nothingIsFoundWhenNothingExists() {
        assertEquals(Optional.empty(), ConfigFile.locate(ROOT, _ -> false));
        assertEquals(Optional.empty(), ConfigFile.unread(ROOT, _ -> false));
    }
}
