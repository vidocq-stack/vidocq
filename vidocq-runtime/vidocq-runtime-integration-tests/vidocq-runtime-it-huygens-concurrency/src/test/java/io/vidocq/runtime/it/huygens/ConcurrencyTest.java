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
package io.vidocq.runtime.it.huygens;

import io.vidocq.runtime.junit.VidocqApplication;
import io.vidocq.runtime.junit.VidocqResponse;
import io.vidocq.runtime.junit.VidocqTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Jakarta Concurrency 3.1 on the Vidocq runtime: the default managed executors Huygens assembles answer
 * the injection points of a REST resource, and the {@code @Asynchronous} interceptor dispatches the call
 * to the managed executor, not the request thread.
 */
@VidocqTest
class ConcurrencyTest {

    @Test
    void aSubmittedTaskRunsOnTheDefaultManagedExecutor(VidocqApplication application) {
        VidocqResponse response = application.get("/api/concurrency/submit");

        assertEquals(200, response.status(), application.log());
        assertEquals("hello", response.body());
    }

    @Test
    void aScheduledTaskRunsAfterItsDelay(VidocqApplication application) {
        VidocqResponse response = application.get("/api/concurrency/scheduled");

        assertEquals(200, response.status(), application.log());
        assertEquals("later", response.body());
    }

    @Test
    void anAsynchronousCallRunsOnAnotherThread(VidocqApplication application) {
        VidocqResponse response = application.get("/api/concurrency/async");

        assertEquals(200, response.status(), application.log());
        assertEquals("async|other", response.body());
    }
}
