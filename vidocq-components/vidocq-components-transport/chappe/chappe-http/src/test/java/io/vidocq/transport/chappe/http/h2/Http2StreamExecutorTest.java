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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.http.internal.Http2ServerResources;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The handler of each HTTP/2 stream runs on the executor the server gives the connection, so that stopping the
 * server interrupts it and waits for it (BUG-20261209-113). A task the executor rejects, the server stopping, is a
 * stream refused with RST_STREAM(REFUSED_STREAM), not a defect that fails the connection.
 */
@Timeout(60)
class Http2StreamExecutorTest {

    @Test
    void theHandlerOfAStreamRunsOnTheGivenExecutorOnAThreadNamedAfterTheStream() {
        var tasks = new AtomicInteger();
        var threadName = new AtomicReference<String>();
        var ended = new CountDownLatch(1);
        var frames = exchange(
                _ -> {
                    threadName.set(Thread.currentThread().getName());
                    return Response.ok("served");
                },
                task -> {
                    tasks.incrementAndGet();
                    Thread.ofVirtual().start(() -> {
                        try {
                            task.run();
                        } finally {
                            ended.countDown();
                        }
                    });
                },
                ended,
                headers(1, true, get()));

        assertEquals(1, tasks.get(), "one task per stream");
        assertEquals("200", status(frames, 1), "the stream is answered");
        assertEquals("chappe-h2-stream-1", threadName.get());
    }

    @Test
    void aStreamTheExecutorRejectsIsRefused() {
        var frames = exchange(
                _ -> Response.ok("unused"),
                _ -> {
                    throw new RejectedExecutionException("stopping");
                },
                new CountDownLatch(0),
                headers(1, true, get()));

        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset, "the stream is refused");
        assertEquals(1, reset.streamId());
        assertEquals(Http2ErrorCode.REFUSED_STREAM.code(), reset.errorCode());
        assertNull(first(frames, TYPE_GOAWAY), "the connection does not fail");
    }

    @Test
    void aConnectionNoServerOwnsRunsEachHandlerOnAThreadOfItsOwn() {
        var thread = new AtomicReference<Thread>();
        var ended = new CountDownLatch(1);
        exchangeWithoutServer(
                _ -> {
                    thread.set(Thread.currentThread());
                    ended.countDown();
                    return Response.ok("served");
                },
                ended,
                headers(1, true, get()));

        assertNotNull(thread.get(), "the handler runs");
        assertNotEquals(Thread.currentThread(), thread.get());
        assertTrue(thread.get().isVirtual(), "on a virtual thread");
    }

    @Test
    void theServerResourcesRefuseNull() {
        var handlers = new OrphanedHandlers();
        assertThrows(NullPointerException.class, () -> new Http2ServerResources(null, Runnable::run));
        assertThrows(NullPointerException.class, () -> new Http2ServerResources(handlers, null));
    }
}
