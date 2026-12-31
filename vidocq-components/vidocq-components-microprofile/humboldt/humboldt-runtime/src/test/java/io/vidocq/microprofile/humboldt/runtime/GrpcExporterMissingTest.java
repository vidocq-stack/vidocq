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
        String withoutGrpc = withoutGrpcExporter(modulePath);
        String testClasses = Path.of("target", "test-classes").toAbsolutePath().toString();
        List<String> command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--module-path", withoutGrpc,
                "--patch-module", "io.vidocq.microprofile.humboldt.runtime=" + testClasses,
                "--add-modules", "ALL-MODULE-PATH",
                "-m", "io.vidocq.microprofile.humboldt.runtime/" + GrpcWithoutTheExporterMain.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), output);
        assertEquals(0, process.exitValue(), output);

        assertTrue(output.contains("GRPC_MODULE false"), output);
        assertTrue(output.contains("REFUSED OTEL_EXPORTER_OTLP_TRACES_PROTOCOL (otel.exporter.otlp.traces.protocol)"
                + " is grpc") && output.contains("io.vidocq.microprofile.humboldt:humboldt-exporter-otlp-grpc"), output);
    }

    /**
     * BUG-20261210-64: the entries were filtered on their whole path, so in a checkout whose own directory named
     * Chappe every entry went, and the JVM could not start. They are filtered on the artifact they hold.
     */
    @Test
    void the_module_path_is_filtered_on_the_artifacts_not_on_the_checkout() {
        String checkout = String.join(File.separator, "", "work", "fix", "chappe-h2-hardening", "humboldt");
        String repository = String.join(File.separator, "", "m2", "io", "vidocq", "transport", "chappe", "chappe-core", "1");
        String modulePath = String.join(File.pathSeparator,
                Path.of(checkout, "humboldt-runtime", "target", "classes").toString(),
                Path.of(checkout, "humboldt-exporter-otlp-grpc", "target", "classes").toString(),
                Path.of(checkout, "humboldt-exporter-otlp", "target", "classes").toString(),
                Path.of(repository, "chappe-core-1.jar").toString(),
                Path.of(checkout, "chappe-http2", "target", "classes").toString(),
                Path.of("", "m2", "humboldt-exporter-otlp-grpc-1.jar").toString(),
                Path.of("", "m2", "vauban-core-1.jar").toString());
        assertEquals(String.join(File.pathSeparator,
                        Path.of(checkout, "humboldt-runtime", "target", "classes").toString(),
                        Path.of(checkout, "humboldt-exporter-otlp", "target", "classes").toString(),
                        Path.of("", "m2", "vauban-core-1.jar").toString()),
                withoutGrpcExporter(modulePath));
    }

    /** {@code modulePath} without the gRPC exporter and the Chappe jars, recognised by their artifact. */
    static String withoutGrpcExporter(String modulePath) {
        return Arrays.stream(modulePath.split(File.pathSeparator))
                .filter(entry -> {
                    String artifact = artifactOf(Path.of(entry));
                    return !artifact.startsWith("humboldt-exporter-otlp-grpc") && !artifact.contains("chappe");
                })
                .collect(Collectors.joining(File.pathSeparator));
    }

    /**
     * The artifact a module path entry holds: the name of a jar, or of the module whose {@code target/classes} it
     * is, as the reactor gives it.
     */
    private static String artifactOf(Path entry) {
        Path name = entry.getFileName();
        Path parent = entry.getParent();
        if (name != null && name.toString().equals("classes") && parent != null && parent.getParent() != null
                && "target".equals(String.valueOf(parent.getFileName()))) {
            name = parent.getParent().getFileName();
        }
        return name == null ? "" : name.toString();
    }
}
