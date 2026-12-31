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
package io.vidocq.microprofile.humboldt.sdk.log.internal;

import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Logger;
import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.ExportContext;
import io.vidocq.microprofile.humboldt.sdk.common.InstrumentationScope;
import io.vidocq.microprofile.humboldt.sdk.common.Resource;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordProcessor;

import java.util.List;

/**
 * Humboldt logger — {@link Logger} facade that produces {@link SdkLogRecordBuilder} instances.
 *
 * <p>Two kinds of records are dropped, because the export would produce the next ones, without end
 * (BUG-20261205-65): those emitted while exporting ({@link ExportContext}), and those of {@link #EXPORT_LOGGERS}. They
 * stay in the application's own log.</p>
 */
public final class SdkLogger implements Logger {

    /**
     * Loggers, by prefix, of what exports on threads {@link ExportContext} does not reach: the exporters of
     * OpenTelemetry's own SDK ({@code humboldt-otel-interop} bridges them) and their OkHttp client, and the traces of
     * the JDK's HTTP client and TLS, off unless a system property turns them on ({@code jdk.httpclient.HttpClient.log},
     * {@code jdk.internal.httpclient.debug}, {@code javax.net.debug}): its selector thread serves every request of a
     * client.
     */
    private static final List<String> EXPORT_LOGGERS = List.of(
            "io.opentelemetry.exporter.", "okhttp3.internal.",
            "jdk.httpclient.", "jdk.internal.httpclient.", "javax.net.ssl");

    private final InstrumentationScope scope;
    private final Resource resource;
    private final Clock clock;
    private final List<LogRecordProcessor> processors;

    public SdkLogger(
            InstrumentationScope scope, Resource resource, Clock clock,
            List<LogRecordProcessor> processors) {
        this.scope = scope;
        this.resource = resource;
        this.clock = clock;
        this.processors = EXPORT_LOGGERS.stream().anyMatch(scope.name()::startsWith) ? List.of() : processors;
    }

    @Override
    public LogRecordBuilder logRecordBuilder() {
        return new SdkLogRecordBuilder(resource, scope, clock, processors);
    }
}
