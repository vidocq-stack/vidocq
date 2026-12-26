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
package io.vidocq.huygens.security;

import io.vidocq.kerckhoffs.api.CallerContext;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.Map;
import java.util.Optional;

/**
 * The {@code "Security"} context provider (PLAN.md H6): captures the caller
 * identity of the submitting thread — the {@link CallerContext} overlay when one
 * is bound, else the request-derived fallback the web layer registered — and binds
 * it on the execution thread for the duration of the task.
 *
 * <p><b>Cleared</b> ({@link #clearedContext(Map)}): binds no caller — the task
 * runs unauthenticated, the exact semantic the spec javadoc of
 * {@link ContextServiceDefinition#SECURITY} defines. Roles are not captured (the
 * servlet API cannot enumerate them, authorization is kerckhoffs K3), so role
 * checks fail closed while a caller is bound.
 */
public final class SecurityThreadContextProvider implements ThreadContextProvider {

    /** This provider's context-type identifier, the spec constant. */
    public static final String TYPE = ContextServiceDefinition.SECURITY;

    @Override
    public String getThreadContextType() {
        return TYPE;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        return new CallerSnapshot(CallerContext.currentCaller());
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return new CallerSnapshot(Optional.empty());
    }
}
