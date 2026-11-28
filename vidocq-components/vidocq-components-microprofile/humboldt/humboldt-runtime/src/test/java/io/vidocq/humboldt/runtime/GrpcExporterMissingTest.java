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
package io.vidocq.humboldt.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Humboldt alone, without {@code humboldt-exporter-otlp-grpc} and without any Chappe jar, as on an application
 * server: {@code humboldt-runtime} still starts (it reads the gRPC exporter only {@code requires static}), and
 * {@code grpc} fails the start with a message that names the artifact. Runs {@link GrpcWithoutTheExporterMain} in a
 * JVM of its own, on the module path of this test minus those jars.
 */
class GrpcExporterMissingTest {

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void grpc_without_the_grpc_exporter_fails_the_start_naming_the_artifact() throws Exception {
        String modulePath = System.getProperty("jdk.module.path");
        assertNotNull(modulePath, "the tests run on the module path");
        String withoutGrpc = Arrays.stream(modulePath.split(File.pathSeparator))
                .filter(entry -> !entry.contains("humboldt-exporter-otlp-grpc") && !entry.contains("chappe"))
                .collect(Collectors.joining(File.pathSeparator));
        String testClasses = Path.of("target", "test-classes").toAbsolutePath().toString();
        List<String> command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--module-path", withoutGrpc,
                "--patch-module", "io.vidocq.humboldt.runtime=" + testClasses,
                "--add-modules", "ALL-MODULE-PATH",
                "-m", "io.vidocq.humboldt.runtime/" + GrpcWithoutTheExporterMain.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), output);
        assertEquals(0, process.exitValue(), output);

        assertTrue(output.contains("GRPC_MODULE false"), output);
        assertTrue(output.contains("REFUSED OTEL_EXPORTER_OTLP_TRACES_PROTOCOL (otel.exporter.otlp.traces.protocol)"
                + " is grpc") && output.contains("io.vidocq.humboldt:humboldt-exporter-otlp-grpc"), output);
    }
}
