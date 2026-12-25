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
package io.vidocq.huygens.core.internal;

import java.util.List;

/**
 * Strategy for generating the contextual proxy class. The default is
 * {@link ClassFileProxyGenerator} (Class-File API, decision of 2026-12-25: code
 * generation first); a factory whose generator fails falls back to the documented
 * JDK dynamic proxy, so the brick stays usable on stacks where generation cannot
 * run (Quarkus, Open Liberty, restrictive modules).
 */
interface ProxyGenerator {

    /**
     * Generates (and defines) a proxy class implementing the given interfaces plus
     * {@link ContextualProxy}, with the constructor
     * {@code (Object delegate, ContextCapture.CapturedContext captured, Map props)}.
     *
     * @throws Exception when the class cannot be generated or defined on this stack —
     *                   the factory then falls back to the JDK dynamic proxy
     */
    Class<?> generate(List<Class<?>> interfaces) throws Exception;
}
