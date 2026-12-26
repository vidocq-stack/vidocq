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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import io.vidocq.vauban.api.AnnotationInstanceFactory;
import java.lang.annotation.Annotation;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The instances of a definition's qualifier classes, built by the container's
 * {@link AnnotationInstanceFactory} — the public SPI for turning a qualifier class
 * name into the annotation instance a bean resolution compares (PLAN.md point 2).
 * The qualifiers of a concurrency definition are member-less classes, so no member
 * literal is ever passed.
 */
final class QualifierInstances {

    Set<Annotation> instances(List<String> classNames) {
        var factory = AnnotationInstanceFactory.find()
                .orElseThrow(() -> new IllegalStateException(
                        "no AnnotationInstanceFactory provider: the container cannot build the qualifier instances"
                                + " of the Huygens definitions " + classNames));
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = QualifierInstances.class.getClassLoader();
        }
        Set<Annotation> instances = new LinkedHashSet<>();
        for (String className : classNames) {
            instances.add(factory.create(load(className, loader), Map.of(), loader));
        }
        return instances;
    }

    private static Class<? extends Annotation> load(String className, ClassLoader loader) {
        try {
            return Class.forName(className, false, loader).asSubclass(Annotation.class);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("the qualifier " + className + " of a Huygens definition cannot be loaded",
                    e);
        }
    }
}
