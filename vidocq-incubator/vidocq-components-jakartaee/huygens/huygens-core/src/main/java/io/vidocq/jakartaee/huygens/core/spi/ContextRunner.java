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
package io.vidocq.jakartaee.huygens.core.spi;

import java.util.Map;

/**
 * Enters the context a captured task must run in. Exported for the code the
 * build generates, not for applications.
 */
public interface ContextRunner {

    Scope enter();

    /**
     * The execution properties of the call a contextual proxy answers, or an empty
     * map when none were given. The generated proxies expose them through
     * {@link ContextualProxyInfo}.
     */
    default Map<String, String> executionProperties() {
        return Map.of();
    }

    interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
