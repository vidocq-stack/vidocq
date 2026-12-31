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

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.Flow;

/**
 * The body of a committed response with no body on the wire (HEAD, 204, 304, a declared length of 0) over HTTP/2: it
 * carries no byte and ends with the servlet pipeline ({@link ResponsePipe#finish()}). Chappe does not read the body of
 * such a response, so that no application producer runs for nothing, unless the body says its end ends the exchange
 * ({@link Body#endsTheExchange()}); this one does, so the stream, and its place among the concurrent streams, last as
 * long as the pipeline (BUG-20261205-87).
 */
final class PipelineEndBody implements Body {

    private final Body delegate;

    PipelineEndBody(Body delegate) {
        this.delegate = delegate;
    }

    @Override
    public long contentLength() {
        return delegate.contentLength();
    }

    @Override
    public InputStream asInputStream() {
        return delegate.asInputStream();
    }

    @Override
    public Flow.Publisher<ByteBuffer> asPublisher() {
        return delegate.asPublisher();
    }

    @Override
    public void release() {
        delegate.release();
    }

    @Override
    public boolean endsTheExchange() {
        return true;
    }
}
