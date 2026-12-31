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
package io.vidocq.jakartaee.foy.spi.session;

/**
 * A session that hands out the object to lock around work that must not run twice for one session, such as the
 * creation of a session-scoped bean by a CDI container.
 *
 * <p>That object is private to the session and is neither the session itself, which the application holds and may
 * lock for its own ends, nor the container's own monitor: a creation that takes long, or runs application code,
 * must never stall the container's work on the session (access tracking, expiry, the session limits). It is the
 * same object for every request of the session, whatever its id becomes, and it is no part of what the session
 * exports at a swap of the application.</p>
 */
public interface SessionMutex {

    /** The object to lock; the same one on every call. */
    Object mutex();
}
