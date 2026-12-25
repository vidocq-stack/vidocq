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

import java.util.Map;

/**
 * A contextual object proxy created by {@code ContextService.createContextualProxy}:
 * carries the execution properties it was created with ({@code null} when created
 * without), which {@code ContextService.getExecutionProperties} reads back.
 *
 * <p>Public so that the JDK dynamic proxy fallback can implement it alongside public
 * application interfaces from any package; the package itself stays unexported, so
 * module-path applications never see it.
 */
public interface ContextualProxy {

    Map<String, String> executionProperties();
}
