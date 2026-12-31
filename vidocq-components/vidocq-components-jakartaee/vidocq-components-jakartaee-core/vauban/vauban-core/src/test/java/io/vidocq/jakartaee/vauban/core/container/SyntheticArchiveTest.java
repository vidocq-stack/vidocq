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
package io.vidocq.jakartaee.vauban.core.container;

import io.vidocq.jakartaee.vauban.core.container.beansxml.AnnotatedFixture;
import io.vidocq.jakartaee.vauban.core.container.beansxml.PlainFixture;
import io.vidocq.jakartaee.vauban.core.container.synthetic.Greeting;
import io.vidocq.jakartaee.vauban.core.container.synthetic.Mock;
import io.vidocq.jakartaee.vauban.core.container.synthetic.MockGreeting;
import io.vidocq.jakartaee.vauban.core.container.synthetic.PlainGreeting;
import io.vidocq.jakartaee.vauban.core.container.synthetic.Producers;
import io.vidocq.jakartaee.vauban.core.container.synthetic.QuietGreeting;
import io.vidocq.jakartaee.vauban.core.container.synthetic.Signal;
import io.vidocq.jakartaee.vauban.core.container.synthetic.Unannotated;
import io.vidocq.jakartaee.vauban.core.container.synthetic.sub.Deep;
import io.vidocq.jakartaee.vauban.core.container.syntheticneighbour.Neighbour;
import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The synthetic bean archive of {@link SeContainerInitializer} (CDI 4.1 §25.1): the classes and the packages the
 * application adds join the bean archives the discovery finds, or stand alone without it, and the archive selects its
 * own alternatives (BUG-20261204-80).
 */
class SyntheticArchiveTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("addPackages scans the package of each class, not its sub-packages")
    void packageAlone() {
        try (var container = synthetic().addPackages(Greeting.class).initialize()) {
            assertBeans(container, true, false);
        }
        try (var container = synthetic().addPackages(false, Greeting.class).initialize()) {
            assertBeans(container, true, false);
        }
        try (var container = synthetic().addPackages(Greeting.class.getPackage()).initialize()) {
            assertBeans(container, true, false);
        }
        try (var container = synthetic().addPackages(false, Greeting.class.getPackage()).initialize()) {
            assertBeans(container, true, false);
        }
    }

    @Test
    @DisplayName("addPackages(true, …) scans the sub-packages too")
    void packageAndSubPackages() {
        try (var container = synthetic().addPackages(true, Greeting.class).initialize()) {
            assertBeans(container, true, true);
        }
        try (var container = synthetic().addPackages(true, Greeting.class.getPackage()).initialize()) {
            assertBeans(container, true, true);
        }
    }

    @Test
    @DisplayName("a package asked for recursively keeps its sub-packages when it is also asked for alone")
    void bothDepths() {
        try (var container = synthetic().addPackages(true, Greeting.class).addPackages(Greeting.class).initialize()) {
            assertBeans(container, true, true);
        }
    }

    @Test
    @DisplayName("a package of a jar: its own classes, with or without the sub-packages, never a neighbour's")
    void packageOfJar() throws Exception {
        var jar = jar(Greeting.class, PlainGreeting.class, Deep.class, Neighbour.class);

        try (var loader = isolated(jar)) {
            try (var container = synthetic().setClassLoader(loader)
                    .addPackages(loader.loadClass(Greeting.class.getName())).initialize()) {
                assertEquals(List.of(true, false, false), areBeans(container, loader));
            }
            try (var container = synthetic().setClassLoader(loader)
                    .addPackages(true, loader.loadClass(Greeting.class.getName())).initialize()) {
                assertEquals(List.of(true, true, false), areBeans(container, loader));
            }
        }
    }

    @Test
    @DisplayName("the synthetic archive behaves like an explicit one: a class needs no bean-defining annotation")
    void explicitArchive() {
        try (var container = synthetic().addPackages(Greeting.class).initialize()) {
            assertTrue(container.select(Unannotated.class).isResolvable(), "a class of an added package");
            assertEquals(List.of("unannotated"), signalled(container));
        }
        try (var container = synthetic().addBeanClasses(Unannotated.class).initialize()) {
            assertTrue(container.select(Unannotated.class).isResolvable(), "an added class");
            assertEquals(List.of("unannotated"), signalled(container));
            var texts = container.select(StringBuilder.class);
            var text = texts.get();
            texts.destroy(text);
            assertEquals("", text.toString(), "what its disposer method leaves");
        }
    }

    @Test
    @DisplayName("what the application adds joins the bean archives the discovery finds")
    void besideDiscovery() throws Exception {
        try (var loader = archiveLoader()) {
            try (var container = SeContainerInitializer.newInstance().setClassLoader(loader)
                    .addBeanClasses(PlainFixture.class).initialize()) {
                assertTrue(container.select(AnnotatedFixture.class).isResolvable(), "the bean archive's bean");
                assertTrue(container.select(PlainFixture.class).isResolvable(), "the added class");
            }
            try (var container = SeContainerInitializer.newInstance().setClassLoader(loader)
                    .addPackages(Greeting.class).initialize()) {
                assertTrue(container.select(AnnotatedFixture.class).isResolvable(), "the bean archive's bean");
                assertBeans(container, true, false);
            }
        }
    }

    @Test
    @DisplayName("disableDiscovery leaves the synthetic archive alone")
    void withoutDiscovery() throws Exception {
        try (var loader = archiveLoader();
             var container = synthetic().setClassLoader(loader).addBeanClasses(PlainFixture.class).initialize()) {
            assertFalse(container.select(AnnotatedFixture.class).isResolvable(), "the bean archive's bean");
            assertTrue(container.select(PlainFixture.class).isResolvable(), "the added class");
        }
    }

    @Test
    @DisplayName("an alternative without a priority is disabled until selectAlternatives names its class")
    void selectedAlternative() {
        try (var container = synthetic().addPackages(Greeting.class).initialize()) {
            assertEquals("plain", container.select(Greeting.class).get().text());
        }
        try (var container = synthetic().addPackages(Greeting.class)
                .selectAlternatives(QuietGreeting.class).initialize()) {
            assertEquals("quiet", container.select(Greeting.class).get().text());
            assertTrue(signalled(container).contains("quiet"), "the observers of a selected alternative");
        }
        try (var container = synthetic().addPackages(Greeting.class)
                .selectAlternatives(MockGreeting.class).initialize()) {
            assertEquals("mock", container.select(Greeting.class).get().text());
        }
    }

    @Test
    @DisplayName("selectAlternatives adds no bean class")
    void selectedButNotAdded() {
        try (var container = synthetic().addBeanClasses(PlainGreeting.class)
                .selectAlternatives(QuietGreeting.class).initialize()) {
            assertEquals("plain", container.select(Greeting.class).get().text());
        }
    }

    @Test
    @DisplayName("selectAlternatives enables the alternative producers of the class it names")
    void selectedProducers() {
        try (var container = synthetic().addPackages(Greeting.class).initialize()) {
            assertFalse(container.select(Integer.class).isResolvable(), "an alternative producer not selected");
        }
        try (var container = synthetic().addPackages(Greeting.class)
                .selectAlternatives(Producers.class).initialize()) {
            assertEquals(7, container.select(Integer.class).get());
            assertEquals(11L, container.select(Long.class).get());
            assertEquals('m', container.select(Character.class).get());
        }
    }

    @Test
    @DisplayName("selectAlternativeStereotypes selects the classes, producer methods and fields with the stereotype")
    @SuppressWarnings("unchecked")
    void selectedStereotype() {
        try (var container = synthetic().addPackages(Greeting.class)
                .selectAlternativeStereotypes(Mock.class).initialize()) {
            assertEquals("mock", container.select(Greeting.class).get().text());
            assertEquals(11L, container.select(Long.class).get());
            assertEquals('m', container.select(Character.class).get());
            assertFalse(container.select(Integer.class).isResolvable(), "an alternative without the stereotype");
        }
    }

    private static SeContainerInitializer synthetic() {
        return SeContainerInitializer.newInstance().disableDiscovery();
    }

    private static void assertBeans(SeContainer container, boolean ofPackage, boolean ofSubPackage) {
        assertEquals(ofPackage, container.select(PlainGreeting.class).isResolvable(), "PlainGreeting is a bean");
        assertEquals(ofSubPackage, container.select(Deep.class).isResolvable(), "Deep is a bean");
    }

    private static List<Boolean> areBeans(SeContainer container, ClassLoader loader) throws ClassNotFoundException {
        var beans = new ArrayList<Boolean>();
        for (var type : List.of(PlainGreeting.class, Deep.class, Neighbour.class)) {
            beans.add(container.select(loader.loadClass(type.getName())).isResolvable());
        }
        return beans;
    }

    private static List<String> signalled(SeContainer container) {
        var signal = new Signal(new ArrayList<>());
        container.getBeanManager().getEvent().fire(signal);
        return signal.receivers();
    }

    /** A loader of the classes of {@code jar} alone: the tests' own directory holds them too. */
    private static URLClassLoader isolated(Path jar) throws IOException {
        var containerApi = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.startsWith("jakarta.")) {
                    return SyntheticArchiveTest.class.getClassLoader().loadClass(name);
                }
                throw new ClassNotFoundException(name);
            }
        };
        return new URLClassLoader(new URL[]{jar.toUri().toURL()}, containerApi);
    }

    /** A loader with a bean archive that holds {@link AnnotatedFixture}. */
    private URLClassLoader archiveLoader() throws IOException, URISyntaxException {
        var root = Files.createDirectories(tmp.resolve("archive"));
        Files.createDirectories(root.resolve("META-INF"));
        Files.writeString(root.resolve("META-INF/beans.xml"), "");
        var target = root.resolve(entryName(AnnotatedFixture.class));
        Files.createDirectories(target.getParent());
        Files.copy(classFile(AnnotatedFixture.class), target);
        return new URLClassLoader(new URL[]{root.toUri().toURL()}, SyntheticArchiveTest.class.getClassLoader());
    }

    private Path jar(Class<?>... types) throws IOException, URISyntaxException {
        var jar = tmp.resolve("archive.jar");
        try (var zip = new JarOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new JarEntry(Greeting.class.getPackageName().replace('.', '/') + "/"));
            zip.closeEntry();
            for (var type : types) {
                zip.putNextEntry(new JarEntry(entryName(type)));
                zip.write(Files.readAllBytes(classFile(type)));
                zip.closeEntry();
            }
        }
        return jar;
    }

    private static String entryName(Class<?> type) {
        return type.getName().replace('.', '/') + ".class";
    }

    private static Path classFile(Class<?> type) throws URISyntaxException {
        return Path.of(type.getResource(type.getSimpleName() + ".class").toURI());
    }
}
