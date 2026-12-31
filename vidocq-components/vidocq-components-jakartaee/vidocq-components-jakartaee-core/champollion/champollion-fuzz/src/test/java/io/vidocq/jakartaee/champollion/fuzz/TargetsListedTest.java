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
package io.vidocq.jakartaee.champollion.fuzz;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.TreeSet;

import com.code_intelligence.jazzer.junit.FuzzTest;
import org.junit.jupiter.api.Test;

/**
 * The nightly run fuzzes what {@code targets.txt} lists, one target per JVM: a target missing from the list would be
 * replayed on its seeds in every build and never fuzzed.
 */
class TargetsListedTest {

    @Test
    void everyFuzzTestOfTheModuleIsListed() throws IOException, URISyntaxException, ClassNotFoundException {
        var classes = Path.of(TargetsListedTest.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        var found = new TreeSet<String>();
        try (var files = Files.walk(classes)) {
            for (var file :
                    files.filter(f -> f.toString().endsWith("FuzzTest.class")).toList()) {
                var relative = classes.relativize(file).toString();
                var name = relative.substring(0, relative.length() - ".class".length())
                        .replace(file.getFileSystem().getSeparator(), ".");
                var type = Class.forName(name, false, TargetsListedTest.class.getClassLoader());
                Arrays.stream(type.getDeclaredMethods())
                        .filter(m -> m.isAnnotationPresent(FuzzTest.class))
                        .forEach(m -> found.add(type.getSimpleName() + "#" + m.getName()));
            }
        }
        var listed = new TreeSet<>(Files.readAllLines(Path.of("targets.txt")));
        listed.removeIf(String::isBlank);
        assertEquals(found, listed);
    }
}
