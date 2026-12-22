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
package io.vidocq.buildinfo;

import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * The public API of a module (Vidocq/vidocq#288): the packages its compiled {@code module-info.class} exports to every
 * module. A package exported {@code to} named modules is not API, and neither is one named {@code internal}, whatever
 * its exports: that segment is the convention for what only the ecosystem's own modules may use.
 */
final class ExportedPackages {

    private static final String DESCRIPTOR = "module-info.class";
    private static final String INTERNAL = "internal";

    private ExportedPackages() {
    }

    /** The packages of the descriptor in the folder of classes, sorted; none without a descriptor. */
    static List<String> of(Path classesDirectory) throws IOException {
        Path descriptor = classesDirectory.resolve(DESCRIPTOR);
        if (!Files.isRegularFile(descriptor)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(descriptor)) {
            return ModuleDescriptor.read(in).exports().stream()
                    .filter(exports -> !exports.isQualified())
                    .map(ModuleDescriptor.Exports::source)
                    .filter(source -> !isInternal(source))
                    .sorted()
                    .toList();
        }
    }

    /** Whether one segment of the package name is {@code internal}. */
    static boolean isInternal(String packageName) {
        return Arrays.asList(packageName.split("\\.")).contains(INTERNAL);
    }
}
