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
package io.vidocq.runtime.extensions.jakartaee.web.naming;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The names the build links to a pool: the data sources of {@code @DataSourceDefinition} outside java:comp/env. */
class BuiltLinksTest {

    private static final String NAME = "java:app/jdbc/orders";
    private static final String POOL = "java:comp/env/jdbc/orders";

    @TempDir
    private Path application;
    @TempDir
    private Path library;

    private final ClassLoader before = Thread.currentThread().getContextClassLoader();
    private URLClassLoader deployment;

    @BeforeEach
    void deploy() throws IOException {
        deployment = new URLClassLoader(new URL[] {application.toUri().toURL(), library.toUri().toURL()}, before);
        Thread.currentThread().setContextClassLoader(deployment);
    }

    @AfterEach
    void undeploy() throws IOException {
        Thread.currentThread().setContextClassLoader(before);
        deployment.close();
    }

    private static void link(Path module, String target) throws IOException {
        Path file = module.resolve("META-INF/vidocq/jndi-links.properties");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "java\\u003aapp/jdbc/orders=" + target.replace(":", "\\u003a") + "\n");
    }

    @Test
    void theLinksOfEveryModuleAreRead() throws IOException {
        assertEquals(Map.of(), BuiltLinks.read(deployment));

        link(application, POOL);
        link(library, POOL);
        assertEquals(Map.of(NAME, POOL), BuiltLinks.read(deployment), "a module that is in two layers is one");
    }

    @Test
    void oneNameWithTwoTargetsRefusesTheStart() throws IOException {
        link(application, POOL);
        link(library, "java:comp/env/other");

        String message = assertThrows(IllegalStateException.class, () -> BuiltLinks.read(deployment)).getMessage();

        assertTrue(message.contains(NAME) && message.contains(POOL) && message.contains("java:comp/env/other"), message);
    }

    @Test
    void theConfigurationThenTheDescriptorsWin() {
        Map<String, String> built = Map.of(NAME, POOL);

        assertEquals(Map.of(NAME, POOL), BuiltLinks.under(built, Map.of(), DescriptorEnvironment.EMPTY));
        assertEquals(Map.of(NAME, "java:comp/env/audit"),
                BuiltLinks.under(built, Map.of(NAME, "java:comp/env/audit"), DescriptorEnvironment.EMPTY));
        var descriptors = DescriptorEnvironment.of(List.of(new DescriptorEnvironment.Declared("resource-ref", NAME,
                null, null, "java:comp/env/audit")), deployment);
        assertEquals(Map.of(), BuiltLinks.under(built, Map.of(), descriptors));
    }

    @Test
    void theExtensionDeclaresThem() throws IOException {
        link(application, POOL);
        var extension = new NamingExtension();

        extension.configure(null);
        assertTrue(ConfiguredNames.declares(NAME));
        assertEquals(POOL, ConfiguredNames.linkedTo(NAME).orElseThrow().toString());

        extension.onStop();
        assertFalse(ConfiguredNames.declares(NAME));
    }
}
