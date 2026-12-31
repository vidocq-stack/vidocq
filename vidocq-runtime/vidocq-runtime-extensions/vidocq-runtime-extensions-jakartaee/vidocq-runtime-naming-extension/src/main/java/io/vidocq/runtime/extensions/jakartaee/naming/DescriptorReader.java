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
package io.vidocq.runtime.extensions.jakartaee.naming;

import io.vidocq.jakartaee.foy.internal.boot.ApplicationSources;
import io.vidocq.jakartaee.foy.internal.webxml.EnvironmentElement;
import jakarta.servlet.ServletException;

import java.util.List;

/**
 * The environment elements of {@code web.xml} and of the web fragments, as Foy reads and merges them. The only class
 * of this module that names Foy ({@code requires static}): it is loaded only when the application has it.
 */
final class DescriptorReader {

    private DescriptorReader() {
    }

    /**
     * What the descriptors of the application of {@code loader} declare.
     *
     * @throws IllegalStateException when a descriptor cannot be read, or says something no name can answer
     */
    static DescriptorEnvironment read(ClassLoader loader) {
        List<EnvironmentElement> elements;
        try {
            elements = ApplicationSources.environment(loader);
        } catch (ServletException unreadable) {
            throw new IllegalStateException("The environment elements of the web descriptors cannot be read: "
                    + unreadable.getMessage(), unreadable);
        }
        return DescriptorEnvironment.of(elements.stream().map(DescriptorReader::declared).toList(), loader);
    }

    private static DescriptorEnvironment.Declared declared(EnvironmentElement e) {
        return new DescriptorEnvironment.Declared(e.element(), e.name(), e.value("env-entry-type").orElse(null),
                e.value("env-entry-value").orElse(null), e.value("lookup-name").orElse(null));
    }
}
