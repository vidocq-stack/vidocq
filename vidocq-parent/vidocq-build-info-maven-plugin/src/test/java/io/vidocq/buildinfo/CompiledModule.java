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

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A test fixture: a {@code module-info.java} and an empty class per package, compiled by the JDK's compiler. */
final class CompiledModule {

    private CompiledModule() {
    }

    /** Compiles the sources written under {@code base/src} into {@code base/target/classes}, which it returns. */
    static Path in(Path base, String moduleInfo, String... packages) throws IOException {
        Path sources = Files.createDirectories(base.resolve("src"));
        Path classes = Files.createDirectories(base.resolve("target/classes"));
        List<String> arguments = new ArrayList<>(List.of("-d", classes.toString()));
        Path descriptor = Files.writeString(sources.resolve("module-info.java"), moduleInfo);
        arguments.add(descriptor.toString());
        for (String pkg : packages) {
            Path folder = Files.createDirectories(sources.resolve(pkg.replace('.', '/')));
            Path type = Files.writeString(folder.resolve("Marker.java"), "package " + pkg + "; public class Marker {}\n");
            arguments.add(type.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)),
                "the fixture compiles");
        return classes;
    }
}
