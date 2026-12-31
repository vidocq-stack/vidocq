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
package io.vidocq.microprofile.humboldt.exporter.otlp.grpc;

import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.Releasable;

import java.net.URI;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * What the three OTLP/gRPC exporters share: the {@link OtlpGrpcSender} they call through, their shutdown, and the
 * release of its connection for a checkpoint ({@link Releasable}).
 */
abstract sealed class OtlpGrpcExporter implements Releasable
        permits OtlpGrpcSpanExporter, OtlpGrpcMetricExporter, OtlpGrpcLogExporter {

    private final OtlpGrpcSender sender;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    OtlpGrpcExporter(OtlpGrpcSender sender) {
        this.sender = sender;
    }

    /** {@link OtlpProtocol#GRPC}, the protocol of every exporter of this module. */
    public final OtlpProtocol protocol() {
        return OtlpProtocol.GRPC;
    }

    /** The collector this exporter calls, {@code scheme://host:port}. */
    public final URI endpoint() {
        return sender.endpoint();
    }

    /**
     * Sends {@code batch}, encoded by {@code encoder}: fails after {@link #shutdown()}, succeeds at once when the
     * batch is empty.
     */
    final CompletableResultCode export(Collection<?> batch, Supplier<byte[]> encoder) {
        if (stopped.get()) return CompletableResultCode.ofFailure();
        if (batch.isEmpty()) return CompletableResultCode.ofSuccess();
        return sender.send(encoder.get());
    }

    /** Completes once every call made so far is answered. */
    public CompletableResultCode flush() {
        return sender.flush();
    }

    /** Refuses the exports that follow, completes once every call made so far is answered, then disconnects. */
    public CompletableResultCode shutdown() {
        stopped.set(true);
        return sender.shutdown();
    }

    /** Lets the connection to the collector go, for a checkpoint: see {@link Releasable}. */
    @Override
    public void release() {
        sender.release();
    }

    @Override
    public void reopen() {
        sender.reopen();
    }
}
