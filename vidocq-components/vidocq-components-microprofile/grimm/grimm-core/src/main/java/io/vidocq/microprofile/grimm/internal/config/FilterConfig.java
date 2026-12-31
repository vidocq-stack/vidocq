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
package io.vidocq.microprofile.grimm.internal.config;

/**
 * Configuration for model filtering and reading.
 *
 * Spec §4.1: MP Config keys:
 * - mp.openapi.filter
 * - mp.openapi.model.reader
 */
public record FilterConfig(
    String filterClassName,
    String modelReaderClassName
) {
    /**
     * Creates a default {@code FilterConfig} with no filters or readers.
     */
    public static FilterConfig defaultConfig() {
        return new FilterConfig(null, null);
    }

    /**
     * Checks if a filter is configured.
     */
    public boolean hasFilter() {
        return filterClassName != null && !filterClassName.isEmpty();
    }

    /**
     * Checks if a model reader is configured.
     */
    public boolean hasModelReader() {
        return modelReaderClassName != null && !modelReaderClassName.isEmpty();
    }
}

