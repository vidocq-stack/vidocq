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

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * A {@link ComputedClassValue} that the registry it computes for reaches weakly, while its owner, the {@code Jsonb},
 * holds it (BUG-20261210-106).
 *
 * <p>The value of a class of an application layer lives in the class, keyed by the {@link ClassValue} weakly; the
 * writers and readers a registry computes reach the registry. Held by the registry, the {@link ClassValue} was
 * reachable from its own values: the class kept every registry, and so every {@code Jsonb}, that had touched it, and
 * an application that builds a {@code Jsonb} per request grew by one per request. Held by the {@code Jsonb} only,
 * the {@link ClassValue} dies with it, and the class drops its values when it next stores one.</p>
 *
 * <p>Should the owner be gone while the registry is still used (a context kept by a serializer), the cache is made
 * again, and lives as long as something else holds it.</p>
 *
 * @param <T> the type of the values
 */
final class OwnedClassCache<T> {

    private final Function<Class<?>, T> compute;
    private final AtomicReference<WeakReference<ComputedClassValue<T>>> values =
            new AtomicReference<>(new WeakReference<>(null));

    /** A cache whose value for a class is {@code compute} applied to it. */
    OwnedClassCache(Function<Class<?>, T> compute) {
        this.compute = compute;
    }

    /** The value of {@code type}, computed on its first call while the cache lives. */
    T get(Class<?> type) {
        return values().get(type);
    }

    /** The cache itself, for the owner to hold as long as the values must be kept. */
    Object owned() {
        return values();
    }

    private ComputedClassValue<T> values() {
        for (;;) {
            WeakReference<ComputedClassValue<T>> held = values.get();
            ComputedClassValue<T> current = held.get();
            if (current != null) return current;
            ComputedClassValue<T> made = new ComputedClassValue<>(compute);
            if (values.compareAndSet(held, new WeakReference<>(made))) return made;
        }
    }
}
