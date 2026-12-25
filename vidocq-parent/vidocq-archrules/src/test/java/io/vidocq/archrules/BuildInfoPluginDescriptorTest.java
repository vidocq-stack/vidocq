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
package io.vidocq.archrules;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The hand-written descriptor of {@code vidocq-build-info-maven-plugin} says what its mojos declare. The check runs
 * here and not in the plugin, which cannot take this library in test scope (README.md): the plugin is a test
 * dependency of this module, its classes a directory in the reactor and a jar from a repository.
 */
class BuildInfoPluginDescriptorTest {

    private static final String MOJO = "io/vidocq/buildinfo/BuildInfoMojo.class";

    @Test
    void theDescriptorSaysWhatTheMojosDeclare() throws IOException, URISyntaxException {
        URL mojo = BuildInfoPluginDescriptorTest.class.getClassLoader().getResource(MOJO);
        assertNotNull(mojo, MOJO + " on the test class path");
        if ("jar".equals(mojo.getProtocol())) {
            String jar = mojo.toString().substring("jar:".length(), mojo.toString().indexOf("!/"));
            try (FileSystem classes = FileSystems.newFileSystem(Path.of(URI.create(jar)))) {
                PluginDescriptors.assertDescribesTheMojos(classes.getPath("/"));
            }
        } else {
            Path file = Path.of(mojo.toURI());
            PluginDescriptors.assertDescribesTheMojos(file.getRoot().resolve(
                    file.subpath(0, file.getNameCount() - Path.of(MOJO).getNameCount())));
        }
    }
}
