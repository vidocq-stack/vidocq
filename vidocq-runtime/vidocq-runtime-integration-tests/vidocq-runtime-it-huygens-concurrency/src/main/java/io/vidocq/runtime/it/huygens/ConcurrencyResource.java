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

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.concurrent.TimeUnit;

/**
 * The default managed executors Huygens assembles, injected into a REST resource: a submitted task, a
 * scheduled one, an {@code @Asynchronous} call, and a {@code runAt} schedule that repeats every second.
 */
@Path("/concurrency")
public class ConcurrencyResource {

    private static final long TIMEOUT_SECONDS = 10;

    @Inject
    ManagedExecutorService executor;

    @Inject
    ManagedScheduledExecutorService scheduledExecutor;

    @Inject
    AsyncService asyncService;

    @Inject
    TickBean tickBean;

    @GET
    @Path("/submit")
    @Produces(MediaType.TEXT_PLAIN)
    public String submit() throws Exception {
        return executor.submit(() -> "hello").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @GET
    @Path("/scheduled")
    @Produces(MediaType.TEXT_PLAIN)
    public String scheduled() throws Exception {
        return scheduledExecutor.schedule(() -> "later", 50, TimeUnit.MILLISECONDS)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * The {@code @Asynchronous} call, and whether it ran on the request thread: the interceptor dispatches
     * the body to the managed executor, so the two threads must differ.
     */
    @GET
    @Path("/async")
    @Produces(MediaType.TEXT_PLAIN)
    public String asynchronous() throws Exception {
        String result = asyncService.call().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return result + "|" + (Thread.currentThread() == asyncService.lastThread() ? "same" : "other");
    }

    /**
     * Starts the {@code runAt} schedule of {@link TickBean}: one call to the intercepted method schedules the
     * repetition, whose future is left to run until the application stops.
     */
    @GET
    @Path("/ticks/start")
    @Produces(MediaType.TEXT_PLAIN)
    public String startTicks() {
        tickBean.tick();
        return "started";
    }

    @GET
    @Path("/ticks")
    @Produces(MediaType.TEXT_PLAIN)
    public String ticks() {
        return Integer.toString(tickBean.ticks());
    }
}
