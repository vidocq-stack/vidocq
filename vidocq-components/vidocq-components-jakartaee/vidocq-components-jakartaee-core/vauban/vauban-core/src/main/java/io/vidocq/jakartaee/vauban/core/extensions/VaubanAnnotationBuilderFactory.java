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
package io.vidocq.jakartaee.vauban.core.extensions;

import io.vidocq.jakartaee.vauban.core.loading.DeploymentClasses;
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilder;
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilderFactory;
import jakarta.enterprise.lang.model.declarations.ClassInfo;

import java.lang.annotation.Annotation;

public final class VaubanAnnotationBuilderFactory implements AnnotationBuilderFactory {

    @Override
    public AnnotationBuilder create(Class<? extends Annotation> annotationType) {
        return new VaubanAnnotationBuilder(annotationType);
    }

    @Override
    @SuppressWarnings("unchecked")
    public AnnotationBuilder create(ClassInfo annotationType) {
        if (!annotationType.isAnnotation()) {
            throw new IllegalArgumentException("Not an annotation type: " + annotationType.name());
        }
        try {
            Class<?> clazz = DeploymentClasses.load(annotationType.name());
            return new VaubanAnnotationBuilder((Class<? extends Annotation>) clazz);
        } catch (ClassNotFoundException e) {
            // The annotation is compiled by this very build, so no loader visible here defines it:
            // the builder keeps its name, and build() skips the member check it needs the Class for.
            return new VaubanAnnotationBuilder(annotationType.name());
        }
    }
}
