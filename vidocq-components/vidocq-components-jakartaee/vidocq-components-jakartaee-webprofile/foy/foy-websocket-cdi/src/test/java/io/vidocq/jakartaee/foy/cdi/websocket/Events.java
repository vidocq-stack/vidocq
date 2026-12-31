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
package io.vidocq.jakartaee.foy.cdi.websocket;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** What the applications of the tests say happened: their loader is a child of the tests' one. */
public final class Events {

    private static final BlockingQueue<String> HEARD = new LinkedBlockingQueue<>();
    private static final AtomicInteger IDS = new AtomicInteger();

    private Events() {
    }

    public static void add(String event) {
        HEARD.add(event);
    }

    /** A number no other instance of a test has: 1 for the first. */
    public static int id() {
        return IDS.incrementAndGet();
    }

    static void clear() {
        HEARD.clear();
        IDS.set(0);
    }

    /** The next {@code count} events, in order; fewer when they do not come within ten seconds. */
    static List<String> next(int count) throws InterruptedException {
        List<String> events = new ArrayList<>();
        while (events.size() < count) {
            String event = HEARD.poll(10, TimeUnit.SECONDS);
            if (event == null) {
                break;
            }
            events.add(event);
        }
        return events;
    }

    static List<String> left() {
        List<String> left = new ArrayList<>();
        HEARD.drainTo(left);
        return left;
    }
}
