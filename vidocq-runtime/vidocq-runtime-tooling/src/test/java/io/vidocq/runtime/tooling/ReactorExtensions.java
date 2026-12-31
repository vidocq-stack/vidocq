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

/**
 * The extension projects of the reactor, read from the disk by the tests of the catalog: a project is a folder its
 * group's pom lists and that has a pom of its own. A folder left by a build before a move is none, though it holds a
 * {@code target/}, a flattened pom and IDE files that git ignores (Vidocq/vidocq#1480 moved
 * {@code vidocq-runtime-extensions-jakartaee-core/} and {@code -web/} into {@code vidocq-runtime-extensions-jakartaee/}).
 */
final class ReactorExtensions {

    private ReactorExtensions() {
    }

    /** The extension projects under {@code extensions}, a folder of groups, sorted. */
    static List<Path> projects(Path extensions) throws IOException {
        List<Path> projects = new ArrayList<>();
        try (var groups = Files.list(extensions)) {
            for (Path group : groups.filter(g -> Files.isRegularFile(g.resolve("pom.xml"))).sorted().toList()) {
                String modules = Files.readString(group.resolve("pom.xml"));
                try (var children = Files.list(group)) {
                    children.filter(p -> modules.contains("<module>" + p.getFileName() + "</module>"))
                            .filter(p -> Files.isRegularFile(p.resolve("pom.xml")))
                            .sorted()
                            .forEach(projects::add);
                }
            }
        }
        return projects;
    }

    /** The extension project whose folder is {@code name}. */
    static Path project(Path extensions, String name) throws IOException {
        return projects(extensions).stream().filter(p -> p.getFileName().toString().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(name + " is no project of the reactor under " + extensions));
    }

}
