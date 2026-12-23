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
package io.vidocq.runtime.junit;

import com.acme.discovery.DiscoveryFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The façade loads a {@code @VidocqTest} class from its layer only while JUnit discovers the test classes. A test that
 * is not a {@code @VidocqTest} and boots Vidocq itself loads the application's classes, test classes included,
 * through the context class loader: it gets the copies of the class path, not a second copy from a layer
 * (BUG-20261223-42).
 *
 * <p>The fixture is in a jar, so that the façade records why it cannot build its layer instead of building one.</p>
 */
class TestLayerFacadeDiscoveryTest {

    private static final String FIXTURE = DiscoveryFixture.class.getName();

    @TempDir
    Path directory;

    @Test
    void outsideADiscoveryAVidocqTestClassComesFromTheParentAndNoLayerIsTried() throws Exception {
        try (URLClassLoader parent = jarOfTheFixture()) {
            TestLayerFacade facade = new TestLayerFacade(parent);
            TestConfiguration configuration = TestConfiguration.of(FIXTURE, parent).orElseThrow();

            assertSame(parent.loadClass(FIXTURE), facade.loadClass(FIXTURE));
            assertTrue(facade.layerOf(configuration).isEmpty());
            assertTrue(facade.failureOf(configuration).isEmpty(), () -> facade.failureOf(configuration).toString());
            facade.close();
        }
    }

    @Test
    void duringADiscoveryTheFacadeLooksForTheLayerOfAVidocqTestClass() throws Exception {
        try (URLClassLoader parent = jarOfTheFixture()) {
            TestLayerFacade facade = new TestLayerFacade(parent);
            TestConfiguration configuration = TestConfiguration.of(FIXTURE, parent).orElseThrow();

            facade.discoveryStarted();
            try {
                assertSame(parent.loadClass(FIXTURE), facade.loadClass(FIXTURE));
            } finally {
                facade.discoveryFinished();
            }
            assertTrue(facade.failureOf(configuration).orElseThrow().getMessage()
                    .contains("is not in a directory of compiled classes"));
            facade.close();
        }
    }

    private URLClassLoader jarOfTheFixture() throws IOException {
        Path jar = directory.resolve("fixture.jar");
        String entry = FIXTURE.replace('.', '/') + ".class";
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(entry);
             OutputStream file = Files.newOutputStream(jar);
             JarOutputStream out = new JarOutputStream(file)) {
            out.putNextEntry(new JarEntry(entry));
            out.write(in.readAllBytes());
            out.closeEntry();
        }
        // no parent: the fixture comes from the jar alone, which is not a directory of compiled classes
        return new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
    }
}
