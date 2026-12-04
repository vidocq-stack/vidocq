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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The classes a project writes in {@code src/main/java}, as their place in the folders says: no source is read.
 *
 * @param packages       the packages that hold a class, sorted
 * @param withoutPackage a file that is in no package, which a Java module cannot hold, or {@code null}
 */
public record JavaSources(List<String> packages, String withoutPackage) {

    private static final String JAVA = ".java";

    public JavaSources {
        packages = List.copyOf(packages);
    }

    /** The sources in {@code root}; none when it is no directory. */
    static JavaSources read(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return new JavaSources(List.of(), null);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(Files::isRegularFile).map(root::relativize).filter(JavaSources::declaresAClass).toList();
        }
        List<String> packages = files.stream().map(Path::getParent).filter(Objects::nonNull)
                .map(p -> p.toString().replace(p.getFileSystem().getSeparator(), ".")).distinct().sorted().toList();
        return new JavaSources(packages, files.stream().filter(f -> f.getParent() == null).map(Path::toString)
                .sorted().findFirst().orElse(null));
    }

    private static boolean declaresAClass(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(JAVA) && !name.equals("module-info.java") && !name.equals("package-info.java");
    }

    boolean empty() {
        return packages.isEmpty() && withoutPackage == null;
    }

    /** The package every class is in or below; empty when they share one segment ({@code com}) or none. */
    Optional<String> commonPackage() {
        if (packages.isEmpty()) {
            return Optional.empty();
        }
        List<String> common = new ArrayList<>(List.of(packages.getFirst().split("\\.", -1)));
        for (String pkg : packages) {
            String[] segments = pkg.split("\\.", -1);
            int shared = 0;
            while (shared < Math.min(common.size(), segments.length) && common.get(shared).equals(segments[shared])) {
                shared++;
            }
            common.subList(shared, common.size()).clear();
        }
        return common.size() < 2 ? Optional.empty() : Optional.of(String.join(".", common));
    }
}
