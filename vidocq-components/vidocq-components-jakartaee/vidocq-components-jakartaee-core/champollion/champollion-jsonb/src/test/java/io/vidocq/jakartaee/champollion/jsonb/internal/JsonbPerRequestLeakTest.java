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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * BUG-20261210-106: the writers and readers a {@code Jsonb} resolves for a class of an application layer are kept in
 * the class, and they reach the registry that resolved them. A registry kept its {@link ClassValue}s strongly, the key
 * of their entries in the class: the class then held every {@code Jsonb} that had touched it, so an application that
 * builds a {@code Jsonb} per request grew by one registry per request. The class keeps the values of a {@code Jsonb}
 * only while that {@code Jsonb} lives, and the {@code Jsonb} keeps them while the class does.
 */
@DisplayName("JSON-B — an application class does not keep the Jsonb that touched it alive (BUG-20261210-106)")
class JsonbPerRequestLeakTest {

    /** The application's type, defined by a loader of its own as an application layer would. */
    public static class Entity {
        public String name = "n";
        public List<Entity> children = new ArrayList<>();
    }

    /** A child loader of the test's that defines {@link Entity} itself. */
    private static final class ApplicationLayer extends URLClassLoader {
        ApplicationLayer() {
            super(new URL[] {JsonbPerRequestLeakTest.class.getProtectionDomain().getCodeSource().getLocation()},
                    JsonbPerRequestLeakTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(Entity.class.getName())) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : findClass(name);
            }
        }
    }

    /** Writes and reads a value of {@code type} with a new {@code Jsonb}; returns its two contexts, weakly. */
    private static List<WeakReference<Object>> oneRequest(Class<?> type) throws ReflectiveOperationException {
        ChampollionJsonb jsonb = new ChampollionJsonbBuilder().buildChampollion();
        Object value = type.getConstructor().newInstance();
        assertEquals("{\"children\":[],\"name\":\"n\"}", jsonb.toJson(value));
        assertNotNull(jsonb.fromJson("{\"name\":\"m\",\"children\":[{\"name\":\"c\"}]}", type));
        return List.of(new WeakReference<>(jsonb.serializationContext()),
                new WeakReference<>(jsonb.deserializationContext()));
    }

    @Test
    void aJsonbPerRequestIsCollected() throws Exception {
        try (ApplicationLayer layer = new ApplicationLayer()) {
            Class<?> type = layer.loadClass(Entity.class.getName());
            List<WeakReference<Object>> first = oneRequest(type);
            // A class drops the values of a dead ClassValue when another one stores a value in it: the next requests.
            for (int i = 0; i < 40 && (first.get(0).get() != null || first.get(1).get() != null); i++) {
                System.gc();
                oneRequest(type);
            }
            assertNull(first.get(0).get(), "the writers of the class keep the registry of a dropped Jsonb");
            assertNull(first.get(1).get(), "the readers of the class keep the registry of a dropped Jsonb");
        }
    }

    @Test
    void aLiveJsonbKeepsWhatItResolved() throws Exception {
        try (ApplicationLayer layer = new ApplicationLayer()) {
            Class<?> type = layer.loadClass(Entity.class.getName());
            ChampollionJsonb jsonb = new ChampollionJsonbBuilder().buildChampollion();
            Object value = type.getConstructor().newInstance();
            String once = jsonb.toJson(value);
            List<WeakReference<Object>> caches = jsonb.classCaches().stream().map(WeakReference::new).toList();
            for (int i = 0; i < 3; i++) System.gc();
            for (WeakReference<Object> cache : caches) assertNotNull(cache.get(), "a cache of a live Jsonb was dropped");
            assertEquals(once, jsonb.toJson(value));
        }
    }
}
