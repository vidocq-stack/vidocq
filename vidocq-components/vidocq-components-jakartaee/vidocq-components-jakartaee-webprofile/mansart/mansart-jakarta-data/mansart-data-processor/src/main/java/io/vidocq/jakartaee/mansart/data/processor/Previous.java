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
package io.vidocq.jakartaee.mansart.data.processor;

import javax.annotation.processing.Filer;
import javax.tools.JavaFileManager;
import java.io.IOException;
import java.util.List;

/**
 * Reads what the previous build wrote into the outputs of this compilation. An IDE compiles the changed sources only,
 * over the output of its previous build (BUG-20261222-58); Maven deletes these files first, so a full build reads
 * nothing.
 */
final class Previous {

    private Previous() {
    }

    /** The text of a file of {@code location}, or an empty text when there is none. */
    static String text(Filer filer, JavaFileManager.Location location, String pkg, String name) {
        try {
            return filer.getResource(location, pkg, name).getCharContent(true).toString();
        } catch (IOException | IllegalArgumentException _) {
            return "";
        }
    }

    /** The lines of a file of {@code location}, comments and blanks left out. */
    static List<String> lines(Filer filer, JavaFileManager.Location location, String pkg, String name) {
        return text(filer, location, pkg, name).lines().map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
    }
}
