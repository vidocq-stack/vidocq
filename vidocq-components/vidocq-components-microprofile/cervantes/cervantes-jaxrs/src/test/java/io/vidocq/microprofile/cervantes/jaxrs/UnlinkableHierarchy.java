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
package io.vidocq.microprofile.cervantes.jaxrs;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.RolesAllowed;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.UnaryOperator;
import java.io.UncheckedIOException;
import java.net.URL;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Resource classes whose hierarchy holds a class with a method that names {@link Missing}, a class absent at run time
 * (an optional dependency left out): {@code getDeclaredMethod} on that class throws a {@code NoClassDefFoundError}
 * (BUG-20261211-41). Load them with {@link #loader}, never directly: the test class loader has {@code Missing}.
 */
final class UnlinkableHierarchy {

    private UnlinkableHierarchy() {
    }

    /** Refused by {@link #loader}. */
    enum Missing { INSTANCE }

    static class OpenBase {
        public void list() { /* stub: only its security annotations are read */ }
    }

    /** Declares nothing a resource method overrides, but cannot list its declared methods. */
    static class UnlinkableMiddle extends OpenBase {
        static Missing optionalFeature() { return Missing.INSTANCE; } // a method of an optional dependency
    }

    @RolesAllowed("user")
    static class UserResource extends UnlinkableMiddle { }

    @RolesAllowed("staff")
    static class StaffMiddle extends OpenBase {
        public void report() { /* stub: only its security annotations are read */ }
        @DenyAll public void purge() { /* stub: only its security annotations are read */ }
        @RolesAllowed({"auditor", "admin"}) public void audit() { /* stub: only its security annotations are read */ }
        static Missing optionalFeature() { return Missing.INSTANCE; } // a method of an optional dependency
    }

    static class StaffResource extends StaffMiddle {
        @Override public void report() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void audit() { /* stub: only its security annotations are read */ }
    }

    static class GenericMiddle<T extends CharSequence> {
        @DenyAll public void create(T item) { /* stub: only its security annotations are read */ }
        static Missing optionalFeature() { return Missing.INSTANCE; } // a method of an optional dependency
    }

    static class GenericResource extends GenericMiddle<String> {
        @Override public void create(String item) { /* stub: only its security annotations are read */ }
        /** An overload: an {@code Integer} is no {@code CharSequence}, the erasure of {@code T}. */
        public void create(Integer item) { /* stub: only its security annotations are read */ }
    }

    /*
     * Generic signatures that name Missing: the methods link (their erased types are present), but their generic
     * parameter types, or the generic supertypes of a class, cannot be read (BUG-20261211-46).
     */

    static class ListFinder {
        @RolesAllowed("admin") public void find(List<Missing> items) { /* stub: only its security annotations are read */ }
        @RolesAllowed("admin") public void findAll(Collection<Missing> items) { /* stub: only its security annotations are read */ }
    }

    static class SetFinder extends ListFinder {
        /** An overload: a {@code Set} is no {@code List}. */
        public void find(Set<String> items) { /* stub: only its security annotations are read */ }
        /** Overrides {@code findAll(Collection<Missing>)}: the same erasure. */
        @Override public void findAll(Collection<Missing> items) { /* stub: only its security annotations are read */ }
        /** An overload: a {@code List} is a {@code Collection}, but another erasure. */
        public void findAll(List<String> items) { /* stub: only its security annotations are read */ }
    }

    interface Listener<E> { }

    static class GenericFinder<T> {
        @RolesAllowed("admin") public void find(T item) { /* stub: only its security annotations are read */ }
    }

    interface Named<N> {
        @DenyAll void name(N value);
    }

    static class ListeningFinder extends GenericFinder<String> implements Listener<Missing>, Named<String> {
        /** An overload: {@code T} is {@code String}. */
        public void find(Integer id) { /* stub: only its security annotations are read */ }
        @Override public void find(String item) { /* stub: only its security annotations are read */ }
        /** Implements {@code Named.name(N)}, an interface listed with the one that cannot be read. */
        @Override public void name(String value) { /* stub: only its security annotations are read */ }
    }

    /**
     * A fresh loader that defines the classes of this file itself and refuses {@link Missing}, as a class path without
     * the optional jar does.
     *
     * @param classFilesReadable whether it serves the class files of these classes as resources, as a jar does; a
     *                           native image or a generated class has none
     */
    static ClassLoader loader(boolean classFilesReadable) {
        return hiding(UnlinkableHierarchy.class.getName(), Missing.class.getName(), classFilesReadable);
    }

    /**
     * A fresh loader that defines the classes whose name starts with {@code prefix} itself, from the class files of the
     * test class path, and refuses the class {@code missing}.
     */
    static ClassLoader hiding(String prefix, String missing, boolean classFilesReadable) {
        return new HidingLoader(prefix, missing, classFilesReadable, UnaryOperator.identity());
    }

    /**
     * As {@link #hiding(String, String, boolean)}, the class files rewritten by {@code rewrite} both where the loader
     * defines a class and where it serves the class file as a resource.
     */
    static ClassLoader hiding(String prefix, String missing, UnaryOperator<byte[]> rewrite) {
        return new HidingLoader(prefix, missing, true, rewrite);
    }

    /** The class of this file {@code fixture} names, as {@code loader} defines it. */
    static Class<?> load(ClassLoader loader, Class<?> fixture) throws ClassNotFoundException {
        return Class.forName(fixture.getName(), true, loader);
    }

    private static final class HidingLoader extends ClassLoader {
        static {
            registerAsParallelCapable();
        }

        private final String prefix;
        private final String missing;
        private final boolean classFilesReadable;

        private final UnaryOperator<byte[]> rewrite;

        HidingLoader(String prefix, String missing, boolean classFilesReadable, UnaryOperator<byte[]> rewrite) {
            super(UnlinkableHierarchy.class.getClassLoader());
            this.rewrite = rewrite;
            this.prefix = prefix;
            this.missing = missing;
            this.classFilesReadable = classFilesReadable;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(prefix)) return super.loadClass(name, resolve);
            if (name.equals(missing)) throw new ClassNotFoundException(name);
            synchronized (getClassLoadingLock(name)) {
                Class<?> defined = findLoadedClass(name);
                if (defined == null) {
                    byte[] bytes = classFile(name);
                    defined = defineClass(name, bytes, 0, bytes.length);
                }
                return defined;
            }
        }

        @Override
        public URL getResource(String name) {
            return !classFilesReadable && name.startsWith(prefix.replace('.', '/')) ? null : super.getResource(name);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            if (!classFilesReadable && name.startsWith(prefix.replace('.', '/'))) return null;
            if (!name.startsWith(prefix.replace('.', '/')) || !name.endsWith(".class")) {
                return super.getResourceAsStream(name);
            }
            try (InputStream in = getParent().getResourceAsStream(name)) {
                return in == null ? null : new java.io.ByteArrayInputStream(rewrite.apply(in.readAllBytes()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private byte[] classFile(String name) throws ClassNotFoundException {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) throw new ClassNotFoundException(name);
                return rewrite.apply(in.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
