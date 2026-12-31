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
package io.vidocq.jakartaee.foy.websocket.it;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** What an application compiled by a test tells it, in order. */
public final class Events {

    private static final long WAIT = 5;
    private static final BlockingQueue<Object> ALL = new LinkedBlockingQueue<>();

    private Events() {
    }

    /** Called by the application. */
    public static void add(Object event) {
        ALL.add(event);
    }

    static void clear() {
        ALL.clear();
    }

    /** The next event; fails without one. */
    static Object next() throws InterruptedException {
        Object event = ALL.poll(WAIT, SECONDS);
        assertNotNull(event, "no event within " + WAIT + " s");
        return event;
    }

    /** Whether nothing more was told so far. */
    static boolean isEmpty() {
        return ALL.isEmpty();
    }
}
