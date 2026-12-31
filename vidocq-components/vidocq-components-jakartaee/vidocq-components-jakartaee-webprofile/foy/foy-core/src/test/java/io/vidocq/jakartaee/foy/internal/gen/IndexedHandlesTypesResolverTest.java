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
package io.vidocq.jakartaee.foy.internal.gen;

import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletContext;
import jakarta.servlet.annotation.HandlesTypes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ModuleDesc;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class IndexedHandlesTypesResolverTest {

    public static class Impl implements Runnable { @Override public void run() { /* not needed by this test */ } }
    /** Marks the classes the initializer receives through their type-level annotation. */
    public @interface Mark { }
    @Mark public static class Marked {}
    public static class Other {}
    /** Implements Runnable and is itself handled by {@link HandledSci}. */
    public static class Handled implements Runnable { @Override public void run() { /* not needed by this test */ } }

    @HandlesTypes({Runnable.class, Mark.class})
    public static class Sci implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }
    @HandlesTypes({Runnable.class, Handled.class})
    public static class HandledSci implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }
    @HandlesTypes({Comparable.class})
    public static class NoMatchSci implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }
    @HandlesTypes({})
    public static class EmptyHandles implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }
    public static class NoHandles implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }

    private final ClassLoader cl = getClass().getClassLoader();
    private final IndexedHandlesTypesResolver resolver =
            new IndexedHandlesTypesResolver(WebComponentRegistry.forClassLoader(cl), cl);

    @Test
    void matchesSubtypesAndAnnotatedClasses() {
        // Gone is unloadable (skipped), Impl is duplicated (matched once), bad lines ignored
        assertEquals(Set.of(Impl.class, Marked.class, Handled.class), resolver.resolve(new Sci()));
    }

    @Test
    void handledTypesAreExcluded() {
        assertEquals(Set.of(Impl.class), resolver.resolve(new HandledSci()));
    }

    @Test
    void handlesTypesWithoutMatchYieldsNull() {
        // ServletContainerInitializer#onStartup: "or null if there are no matches".
        assertNull(resolver.resolve(new NoMatchSci()));
    }

    @Test
    void emptyHandlesTypesYieldsNull() {
        assertNull(resolver.resolve(new EmptyHandles()));
    }

    @Test
    void noHandlesTypesYieldsNull() {
        assertNull(resolver.resolve(new NoHandles()));
    }

    private static final String INDEX = "META-INF/foy/class-index.list";

    /** Marks {@link Located}, listed by the class index of a module the loader does not show. */
    @Retention(RetentionPolicy.RUNTIME)
    public @interface LocatedMark { }
    @LocatedMark public static class Located {}
    @HandlesTypes(LocatedMark.class)
    public static class LocatedSci implements ServletContainerInitializer {
        @Override public void onStartup(Set<Class<?>> c, ServletContext ctx) { /* not needed by this test */ }
    }

    /**
     * A module patched with {@code --patch-module}, as Surefire patches the test output into the application's module
     * on the module path: the loader shows one resource of a name for the module, the patch's, and the class index the
     * test compilation wrote hid the application's. The resolver reads the index at the module's own location too
     * (BUG-20261210-123). Patching applies to the boot layer only; the test hides the index of a layer of its own.
     */
    @Test
    void readsTheClassIndexAtTheLocationOfAModuleTheLoaderDoesNotShow(@TempDir Path dir) throws IOException {
        ModuleLayer layer = moduleWithIndex(dir, "foy.test.located");
        ClassLoader patched = hiding(layer.findLoader("foy.test.located"), dir);
        assertTrue(Collections.list(layer.findLoader("foy.test.located").getResources(INDEX)).stream()
                .anyMatch(url -> under(url, dir)), "the module's index, which the loader shows without the patch");
        assertFalse(Collections.list(patched.getResources(INDEX)).stream().anyMatch(url -> under(url, dir)),
                "what the patch hides");

        IndexedHandlesTypesResolver withLayer = new IndexedHandlesTypesResolver(
                WebComponentRegistry.forClassLoader(patched), patched, List::of, List.of(ModuleLayer.boot(), layer));

        assertEquals(Set.of(Located.class), withLayer.resolve(new LocatedSci()));
    }

    @Test
    void theIndexOfAModuleTheLoaderDoesNotLoadIsNotRead(@TempDir Path dir) throws IOException {
        ModuleLayer layer = moduleWithIndex(dir, "foy.test.unseen");

        // The resolver's loader is the parent of the layer's: the module is not among what it loads.
        IndexedHandlesTypesResolver unseen = new IndexedHandlesTypesResolver(
                WebComponentRegistry.forClassLoader(cl), cl, List::of, List.of(ModuleLayer.boot(), layer));

        assertNull(unseen.resolve(new LocatedSci()));
    }

    /** A layer over the boot layer of one exploded module, {@code name}, whose class index lists {@link Located}. */
    private ModuleLayer moduleWithIndex(Path dir, String name) throws IOException {
        Files.writeString(Files.createDirectories(dir.resolve("META-INF/foy")).resolve("class-index.list"),
                "# foy class index v1\n" + Located.class.getName() + "|java.lang.Object|"
                        + LocatedMark.class.getName() + "\n");
        Files.write(dir.resolve("module-info.class"), ClassFile.of().buildModule(ModuleAttribute.of(
                ModuleDesc.of(name),
                module -> module.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null))));
        ModuleLayer boot = ModuleLayer.boot();
        Configuration configuration = boot.configuration()
                .resolve(ModuleFinder.of(dir), ModuleFinder.of(), Set.of(name));
        return boot.defineModulesWithOneLoader(configuration, cl);
    }

    /** A loader over {@code parent} whose resources leave out those under {@code hidden}, as a patch hides them. */
    private static ClassLoader hiding(ClassLoader parent, Path hidden) {
        return new ClassLoader("patched", parent) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                List<URL> kept = new ArrayList<>();
                for (URL url : Collections.list(super.getResources(name))) {
                    if (!under(url, hidden)) kept.add(url);
                }
                return Collections.enumeration(kept);
            }
        };
    }

    /** Whether {@code url} is a file under {@code dir}, symbolic links resolved (a temporary directory may be one). */
    private static boolean under(URL url, Path dir) {
        try {
            return "file".equals(url.getProtocol())
                    && Path.of(url.toURI()).toRealPath().startsWith(dir.toRealPath());
        } catch (IOException | URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
