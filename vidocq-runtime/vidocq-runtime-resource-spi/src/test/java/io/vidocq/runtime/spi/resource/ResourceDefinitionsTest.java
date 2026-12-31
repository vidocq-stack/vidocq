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
package io.vidocq.runtime.spi.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResourceDefinitionsTest {

    private static ClassLoader jar(Path root, String type, String text) throws IOException {
        Path file = root.resolve(ResourceDefinitionFile.path(type));
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return new URLClassLoader(new URL[] {root.toUri().toURL()}, null);
    }

    private static ResourceDefinition of(String type, String name, String url) {
        return new ResourceDefinition(type, name, "@X", Map.of("url", url), Map.of());
    }

    @TempDir
    Path one;

    @TempDir
    Path two;

    @Test
    void givesOnlyTheAskedType() throws IOException {
        var source = of("datasource", "java:app/a", "u");
        jar(one, "datasource", ResourceDefinitionFile.write(List.of(source)));
        ClassLoader loader = jar(one, "executor",
                ResourceDefinitionFile.write(List.of(of("executor", "java:app/b", "u"))));
        assertEquals(List.of(source), ResourceDefinitions.of("datasource", loader, List.of()));
    }

    @Test
    void theSameFileTwiceIsOneDefinition() throws IOException {
        String text = ResourceDefinitionFile.write(List.of(of("datasource", "java:app/a", "u")));
        jar(one, "datasource", text);
        jar(two, "datasource", text);
        var loader = new URLClassLoader(new URL[] {one.toUri().toURL(), two.toUri().toURL()}, null);
        assertEquals(1, ResourceDefinitions.of("datasource", loader, List.of()).size());
    }

    @Test
    void aProviderReplacesTheFile() throws IOException {
        ClassLoader loader = jar(one, "datasource",
                ResourceDefinitionFile.write(List.of(of("datasource", "java:app/a", "old"))));
        var declared = of("datasource", "java:app/a", "new");
        assertEquals(List.of(declared), ResourceDefinitions.of("datasource", loader, List.of(_ -> List.of(declared))));
    }

    @Test
    void namesTheBrokenFile() throws IOException {
        ClassLoader loader = jar(one, "datasource", "nodot=1\n");
        List<ResourceDeclarations> noProviders = List.of();
        var failure = assertThrows(IllegalStateException.class,
                () -> ResourceDefinitions.of("datasource", loader, noProviders));
        assertTrue(failure.getMessage().contains(ResourceDefinitionFile.path("datasource")));
    }

    @Test
    void asksTheProvidersWithoutAClassLoader() {
        var declared = of("datasource", "java:app/a", "u");
        assertEquals(List.of(declared), ResourceDefinitions.of("datasource", null, List.of(_ -> List.of(declared))));
    }

    @Test
    void loadsItsProvidersFromTheModule() {
        assertEquals(List.of(), ResourceDefinitions.of("datasource", null));
    }
}
