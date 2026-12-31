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

import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import io.vidocq.jakartaee.vauban.core.bean.model.BeanId;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The instance overrides of one container. The table is an immutable copy swapped on each change and {@code null}
 * while empty, so that a request already running on another thread sees an override set after it started. Only a
 * container built with {@code instanceOverrides(true)} reads it: a client proxy call of any other container never
 * reaches it.
 */
final class InstanceOverrideTable {

    /** Each bean's override, held by its handle: only that handle can remove it. */
    private final AtomicReference<Map<BeanId, Handle>> overrides = new AtomicReference<>();

    /** The override of the bean {@code id}, or {@code null}. */
    Object get(BeanId id) {
        Map<BeanId, Handle> current = overrides.get();
        Handle handle = current == null ? null : current.get(id);
        return handle == null ? null : handle.instance;
    }

    synchronized InstanceOverrides.Handle put(BeanId id, Object instance, String beanName) {
        Map<BeanId, Handle> current = overrides.get();
        if (current != null && current.containsKey(id)) {
            throw new IllegalStateException(beanName + " already has an instance override: close it first");
        }
        Handle handle = new Handle(id, instance);
        Map<BeanId, Handle> next = current == null ? new HashMap<>() : new HashMap<>(current);
        next.put(id, handle);
        overrides.set(Map.copyOf(next));
        return handle;
    }

    synchronized void clear() {
        overrides.set(null);
    }

    private final class Handle implements InstanceOverrides.Handle {

        private final BeanId id;
        private final Object instance;

        Handle(BeanId id, Object instance) {
            this.id = id;
            this.instance = instance;
        }

        /** Puts the bean back, unless this override was already closed, or dropped with the container. */
        @Override
        public void close() {
            synchronized (InstanceOverrideTable.this) {
                Map<BeanId, Handle> current = overrides.get();
                if (current == null || current.get(id) != this) {
                    return;
                }
                Map<BeanId, Handle> next = new HashMap<>(current);
                next.remove(id);
                overrides.set(next.isEmpty() ? null : Map.copyOf(next));
            }
        }
    }
}
