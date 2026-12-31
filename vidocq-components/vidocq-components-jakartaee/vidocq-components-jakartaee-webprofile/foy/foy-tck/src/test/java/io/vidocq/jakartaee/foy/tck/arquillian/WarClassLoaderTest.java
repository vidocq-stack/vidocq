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
package io.vidocq.jakartaee.foy.tck.arquillian;

import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WarClassLoaderTest {

    /** A class of a war. */
    public static final class InClasses {
    }

    /** A class of a lib jar. */
    public static final class InLib {
    }

    private static final String SERVICE = "META-INF/services/app.Service";

    private static WarClassLoader loader() throws Exception {
        WebArchive war = ShrinkWrap.create(WebArchive.class, "app.war").addClass(InClasses.class)
                .addAsLibrary(ShrinkWrap.create(JavaArchive.class, "lib.jar").addClass(InLib.class)
                        .addAsManifestResource(new StringAsset("app.Mine"), "services/app.Service"));
        return WarClassLoader.of(war, WarClassLoaderTest.class.getClassLoader());
    }

    @Test
    void theClassesOfTheWarAreItsOwnAndTheOthersAreShared() throws Exception {
        try (var loader = loader()) {
            for (Class<?> type : new Class<?>[] {InClasses.class, InLib.class}) {
                Class<?> own = loader.loadClass(type.getName());
                assertNotSame(type, own);
                assertSame(loader, own.getClassLoader());
            }
            assertSame(WarClassLoaderTest.class, loader.loadClass(WarClassLoaderTest.class.getName()));
            assertSame(jakarta.servlet.Servlet.class, loader.loadClass("jakarta.servlet.Servlet"));
        }
    }

    @Test
    void aServiceFileOfALibJarBelongsToTheWar() throws Exception {
        try (var loader = loader()) {
            assertEquals(1, Collections.list(loader.getResources(SERVICE)).size());
            assertTrue(loader.getResource(SERVICE).toString().contains("lib.jar"));
            assertFalse(getClass().getClassLoader().getResources(SERVICE).hasMoreElements());
        }
    }

    @Test
    void closingDeletesTheFilesOfTheWar() throws Exception {
        var loader = loader();
        Path classes = Path.of(loader.getURLs()[0].toURI());
        assertTrue(Files.isDirectory(classes));

        loader.close();

        assertFalse(Files.exists(classes));
    }
}
