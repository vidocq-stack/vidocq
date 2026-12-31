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
package io.vidocq.jakartaee.peano.spi;

import java.util.Collection;

/**
 * Service implemented inside an application module to supply its direct accessors.
 * Register implementations with a Java module provides directive.
 * Providers return complete tables, without requiring an export or opens directive
 * for the application package. Peano loads the providers once per expression factory, or
 * per compiled expression class, and shares the returned tables across threads and contexts.
 */
public interface AccessorProvider {
    /**
     * Returns the tables contributed by this provider.
     *
     * @return non-null tables with distinct non-null target types
     */
    Collection<? extends AccessorTable> accessors(); // NOSONAR java:S1452 - signature emitted into the generated provider of every application, frozen for 1.x
}

