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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hold of a commit that failed before its body pipe existed (BUG-20261216-03): a client that leaves while
 * it waits for the pipeline has no write to fail, and the wait goes on to the end of the pipeline.
 */
class ExchangeHoldWithoutPipeTest {

    /** A request whose client is gone already: the disconnect callback runs at once, then the pipeline ends. */
    private static final class LeftRequest implements Request {
        private final CompletableFuture<Void> pipelineEnded;

        LeftRequest(CompletableFuture<Void> pipelineEnded) {
            this.pipelineEnded = pipelineEnded;
        }

        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create("http://localhost/"); }
        @Override public String path() { return "/"; }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public Headers headers() { return Headers.empty(); }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }

        @Override
        public boolean onDisconnect(Runnable callback) {
            callback.run();
            pipelineEnded.complete(null);
            return true;
        }
    }

    @Test
    void aClientThatLeavesFailsNoWriteWhenThereIsNoPipe() {
        var pipelineEnded = new CompletableFuture<Void>();
        var hold = new ExchangeHold(new LeftRequest(pipelineEnded), null, false, pipelineEnded);

        assertDoesNotThrow(hold::run);
        assertTrue(pipelineEnded.isDone());
    }
}
