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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.ServerSettings;
import io.vidocq.transport.chappe.api.settings.TlsSettings;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Trust material ({@code tls.trust-cert}, {@code tls.trust-store}) while {@code tls.client-auth} is {@code none}: the
 * start goes on, no client certificate is asked for, and a WARNING names both keys (BUG-20261221-43).
 */
class TlsTrustWithoutClientAuthLogTest {

    private static final String LOGGER = "io.vidocq.transport.chappe.api.settings.TlsMaterial";

    @TempDir
    static Path dir;

    private static Path keyStore;
    private static Path trustStore;
    private static Path trustCert;

    @BeforeAll
    static void files() throws Exception {
        KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trust = TlsFixtures.trustStore(TlsFixtures.certificate(keys, "server"));
        keyStore = store(keys, "server.p12");
        trustStore = store(trust, "trust.p12");
        trustCert = dir.resolve("trust.pem");
        Files.writeString(
                trustCert,
                "-----BEGIN CERTIFICATE-----\n"
                        + java.util.Base64.getMimeEncoder(64, "\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                                .encodeToString(
                                        TlsFixtures.certificate(keys, "server").getEncoded())
                        + "\n-----END CERTIFICATE-----\n");
    }

    @Test
    void aTrustCertWithoutClientAuthIsAcceptedWithAWarningNamingBothKeys() {
        int before = CapturingLoggerFinder.RECORDS.size();

        TlsSettings tls = https(Map.of("tls.trust-cert", trustCert.toString()));

        assertEquals(ClientAuth.NONE, tls.clientAuth());
        List<String> warnings = warningsSince(before);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("tls.trust-cert"), warnings.toString());
        assertTrue(warnings.getFirst().contains("tls.client-auth"), warnings.toString());
    }

    @Test
    void aTrustStoreWithClientAuthNoneIsAcceptedWithAWarningNamingBothKeys() {
        int before = CapturingLoggerFinder.RECORDS.size();

        TlsSettings tls = https(Map.of(
                "tls.trust-store",
                trustStore.toString(),
                "tls.trust-store-password",
                new String(TlsFixtures.PASSWORD),
                "tls.client-auth",
                "none"));

        assertEquals(ClientAuth.NONE, tls.clientAuth());
        List<String> warnings = warningsSince(before);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("tls.trust-store"), warnings.toString());
        assertTrue(warnings.getFirst().contains("tls.client-auth"), warnings.toString());
    }

    @Test
    void trustMaterialWithAClientCertificateAskedForWarnsOfNothing() {
        int before = CapturingLoggerFinder.RECORDS.size();

        https(Map.of("tls.trust-cert", trustCert.toString(), "tls.client-auth", "request"));
        https(Map.of());

        assertEquals(List.of(), warningsSince(before));
    }

    /** The TLS settings of the {@code https} listener of the key store and {@code more}. */
    private static TlsSettings https(Map<String, String> more) {
        Map<String, String> values = new HashMap<>(more);
        values.put("tls.key-store", keyStore.toString());
        values.put("tls.key-store-password", new String(TlsFixtures.PASSWORD));
        return ServerSettings.read(ChappeSettings.of(values))
                .https()
                .orElseThrow()
                .tls()
                .orElseThrow();
    }

    /** The WARNING messages of the TLS settings since the record {@code before}, from a snapshot of the list. */
    private static List<String> warningsSince(int before) {
        return CapturingLoggerFinder.RECORDS.stream()
                .skip(before)
                .filter(entry -> LOGGER.equals(entry.logger()) && entry.level() == System.Logger.Level.WARNING)
                .map(CapturingLoggerFinder.Entry::message)
                .toList();
    }

    private static Path store(KeyStore keyStore, String name) throws Exception {
        Path file = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(file)) {
            keyStore.store(out, TlsFixtures.PASSWORD);
        }
        return file;
    }
}
