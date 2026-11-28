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
package io.vidocq.runtime.maven.dev;

import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code vidocq.dev.httpsSelfSigned}: the certificate the dev goal generates and hands to the application. */
class DevHttpsTest {

    @TempDir
    Path buildDir;

    @Test
    void theApplicationGetsTheGeneratedCertificateAndItsKey() throws Exception {
        Map<String, String> properties = new LinkedHashMap<>(Map.of("vidocq.profile", "dev"));

        String line = DevHttps.selfSigned(properties, buildDir);

        Path directory = buildDir.resolve("vidocq-dev").resolve("tls");
        assertEquals(directory.resolve("localhost-cert.pem").toAbsolutePath().toString(),
                properties.get("vidocq.tls.cert"));
        assertEquals(directory.resolve("localhost-key.pem").toAbsolutePath().toString(),
                properties.get("vidocq.tls.key"));
        assertEquals("dev", properties.get("vidocq.profile"));
        assertTrue(line.contains("generated in " + directory), line);
        try (InputStream in = Files.newInputStream(Path.of(properties.get("vidocq.tls.cert")))) {
            X509Certificate certificate =
                    (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            assertEquals("CN=localhost,O=Vidocq dev mode", certificate.getSubjectX500Principal().getName());
        }
    }

    @Test
    void aRestartKeepsTheCertificate() throws Exception {
        DevHttps.selfSigned(new LinkedHashMap<>(), buildDir);
        byte[] first = Files.readAllBytes(buildDir.resolve("vidocq-dev/tls/localhost-cert.pem"));

        String line = DevHttps.selfSigned(new LinkedHashMap<>(), buildDir);

        assertTrue(line.contains("kept from "), line);
        assertArrayEquals(first, Files.readAllBytes(buildDir.resolve("vidocq-dev/tls/localhost-cert.pem")));
    }

    @Test
    void keyMaterialGivenAsASystemPropertyIsRefused() {
        for (String key : List.of("vidocq.tls.cert", "vidocq.tls.key", "vidocq.tls.key-store")) {
            Map<String, String> properties = new LinkedHashMap<>(Map.of(key, "/somewhere"));

            MojoExecutionException e = assertThrows(MojoExecutionException.class,
                    () -> DevHttps.selfSigned(properties, buildDir));

            assertTrue(e.getMessage().contains(key), e.getMessage());
            assertTrue(e.getMessage().contains("vidocq.dev.httpsSelfSigned"), e.getMessage());
            assertFalse(Files.exists(buildDir.resolve("vidocq-dev")), "nothing generated");
        }
    }

    @Test
    void aBuildDirectoryThatCannotBeWrittenFailsTheGoal() throws Exception {
        Path file = Files.writeString(buildDir.resolve("not-a-directory"), "x");

        Map<String, String> properties = new LinkedHashMap<>();
        MojoExecutionException e = assertThrows(MojoExecutionException.class,
                () -> DevHttps.selfSigned(properties, file));

        assertTrue(e.getMessage().contains("self-signed certificate"), e.getMessage());
    }
}
