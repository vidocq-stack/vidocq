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
package io.vidocq.microprofile.humboldt.runtime;

import java.util.Map;

/**
 * Run by {@link GrpcExporterMissingTest} in a JVM whose module path holds neither
 * {@code humboldt-exporter-otlp-grpc} nor Chappe: configures {@code grpc} and prints how the start fails.
 */
public final class GrpcWithoutTheExporterMain {

    private GrpcWithoutTheExporterMain() {}

    /** @param args the protocol key to set to {@code grpc}; the traces one when none is given */
    public static void main(String... args) {
        String protocolKey = args.length > 0 ? args[0] : "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL";
        EnvConfig env = EnvConfig.of(Map.of(
                "OTEL_SDK_DISABLED", "false",
                "OTEL_TRACES_EXPORTER", "otlp",
                "OTEL_METRICS_EXPORTER", "none",
                "OTEL_LOGS_EXPORTER", "none",
                protocolKey, "grpc"), Map.of());
        try (var _ = HumboldtAutoConfigure.configure(env)) {
            System.out.println("STARTED");
        } catch (IllegalStateException e) {
            System.out.println("REFUSED " + e.getMessage());
        }
        boolean grpcModule = ModuleLayer.boot().findModule("io.vidocq.microprofile.humboldt.exporter.otlp.grpc").isPresent();
        System.out.println("GRPC_MODULE " + grpcModule);
    }
}
