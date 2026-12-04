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
package io.vidocq.vauban.core.interceptor;

import io.vidocq.vauban.core.bean.model.EnhancedBindings;
import io.vidocq.vauban.indexer.model.DotName;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The methods and constructors of one bean class whose interceptor bindings an {@code @Enhancement} changed, with the
 * instances of the bindings it added, built once, while the container starts. Written with loops: a lambda is a class
 * to load at each start (vauban#347).
 */
final class EnhancedMembers {

    /** The annotation types a member lost, and the bindings it gained. */
    private record Change(Set<DotName> removed, List<Annotation> added) {
    }

    /** What changed, by the keys of {@link EnhancedBindings}. */
    private final Map<String, Change> changes = new HashMap<>();

    private List<Annotation> methodAnnotations = List.of();

    void put(String key, Set<DotName> removed, List<Annotation> added) {
        changes.put(key, new Change(removed, added));
    }

    /**
     * {@code declared}, the annotations the member {@code key} declares, once changed, one per type: an added one
     * replaces the declared one of its type.
     */
    Annotation[] annotationsOf(String key, Annotation[] declared) {
        var change = changes.get(key);
        if (change == null) {
            return declared;
        }
        var byType = new LinkedHashMap<String, Annotation>();
        for (var annotation : declared) {
            var name = annotation.annotationType().getName();
            if (!change.removed().contains(DotName.of(name))) {
                byType.put(name, annotation);
            }
        }
        for (var annotation : change.added()) {
            byType.put(annotation.annotationType().getName(), annotation);
        }
        return byType.values().toArray(new Annotation[0]);
    }

    /**
     * Keeps the annotations of the methods of the class once changed: {@code declared}, those of the methods it
     * declares, and the bindings added to a method it inherits.
     */
    void keepMethodAnnotations(List<Annotation> declared, Set<String> declaredKeys) {
        var annotations = new ArrayList<>(declared);
        for (var change : changes.entrySet()) {
            if (!declaredKeys.contains(change.getKey()) && !EnhancedBindings.isConstructor(change.getKey())) {
                annotations.addAll(change.getValue().added());
            }
        }
        methodAnnotations = List.copyOf(annotations);
    }

    List<Annotation> methodAnnotations() {
        return methodAnnotations;
    }
}
