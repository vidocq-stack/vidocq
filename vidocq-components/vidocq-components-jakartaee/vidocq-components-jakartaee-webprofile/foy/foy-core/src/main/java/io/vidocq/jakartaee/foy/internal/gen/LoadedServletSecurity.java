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

import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.ServletSecurity;

/**
 * The reflective fallback of {@link ClassFileDescriptorReader} for {@code @ServletSecurity}: a class
 * whose bytes cannot be read (a runtime-defined subclass, a class loader that serves no class files,
 * stale bytes) is asked for the annotation it declares, since ignoring it would deploy a protected
 * servlet without its constraint. So is a class from a directory, whose class file dev mode may already
 * have compiled anew while the loaded class runs (BUG-20261210-154).
 */
final class LoadedServletSecurity {

    private LoadedServletSecurity() {
    }

    /**
     * The {@code @ServletSecurity} the loaded class {@code type} itself declares, {@code null} without one.
     *
     * @throws IllegalArgumentException when the annotation is misused
     */
    static ServletSecurityElement declaredBy(Class<?> type) {
        ServletSecurity declared = type.getDeclaredAnnotation(ServletSecurity.class);
        if (declared == null) {
            return null;
        }
        try {
            return new ServletSecurityElement(declared);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(type.getName() + ": invalid @ServletSecurity: " + e.getMessage(), e);
        }
    }
}
