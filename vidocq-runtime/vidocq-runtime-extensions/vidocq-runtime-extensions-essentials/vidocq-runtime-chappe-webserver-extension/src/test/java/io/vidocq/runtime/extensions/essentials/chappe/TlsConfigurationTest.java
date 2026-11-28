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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.chappe.api.ClientAuth;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@code vidocq.https.*} and {@code vidocq.tls.*} turn into, and what they refuse, before any socket. */
class TlsConfigurationTest {

    private static TlsFiles files;

    @BeforeAll
    static void generate() throws Exception {
        files = TlsFiles.generate();
    }

    @AfterAll
    static void delete() throws Exception {
        files.delete();
    }

    @Test
    void noKeyMaterialMeansNoHttpsListener() {
        assertTrue(resolve(Map.of()).isEmpty());
    }

    @Test
    void pemCertificateAndKeyEnableHttpsOnPort8443OfTheHttpHost() {
        TlsConfiguration.Https https = resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString())).orElseThrow();

        assertEquals(8443, https.port());
        assertEquals("10.0.0.7", https.host());
        assertEquals(ClientAuth.NONE, https.clientAuth());
        assertTrue(https.httpEnabled());
        assertEquals("TLS", https.sslContext().getProtocol());
    }

    @Test
    void anEncryptedPemKeyIsReadWithItsPassword() {
        assertTrue(resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverEncryptedKey.toString(),
                "vidocq.tls.key-password", TlsFiles.KEY_PASSWORD)).isPresent());
    }

    @Test
    void anEncryptedPemKeyWithoutItsPasswordFailsNamingTheKey() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverEncryptedKey.toString())));
        assertTrue(e.getMessage().contains("vidocq.tls.key-password"), e.getMessage());
    }

    @Test
    void aWrongKeyPasswordFailsWithoutPrintingIt() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverEncryptedKey.toString(),
                "vidocq.tls.key-password", "not-the-password-77")));
        assertTrue(e.getMessage().contains("vidocq.tls.key"), e.getMessage());
        assertFalse(fullText(e).contains("not-the-password-77"), fullText(e));
    }

    @Test
    void aPkcs12KeyStoreEnablesHttps() {
        Optional<TlsConfiguration.Https> https = resolve(Map.of(
                "vidocq.tls.key-store", files.serverStore.toString(),
                "vidocq.tls.key-store-password", TlsFiles.PASSWORD,
                "vidocq.https.port", "9443",
                "vidocq.https.host", "127.0.0.1"));

        assertEquals(9443, https.orElseThrow().port());
        assertEquals("127.0.0.1", https.orElseThrow().host());
    }

    @Test
    void aJksKeyStoreIsReadWithItsType() throws Exception {
        assertTrue(resolve(Map.of(
                "vidocq.tls.key-store", files.serverJks().toString(),
                "vidocq.tls.key-store-type", "JKS",
                "vidocq.tls.key-store-password", TlsFiles.PASSWORD)).isPresent());
    }

    @Test
    void aWrongKeyStorePasswordFailsWithoutPrintingIt() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.key-store", files.serverStore.toString(),
                "vidocq.tls.key-store-password", "wrong-store-secret-99")));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
        assertFalse(fullText(e).contains("wrong-store-secret-99"), fullText(e));
    }

    @Test
    void aKeyStoreWithoutPasswordFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.key-store", files.serverStore.toString())));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store-password"), e.getMessage());
    }

    @Test
    void aCertificateWithoutItsKeyFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString())));
        assertTrue(e.getMessage().contains("vidocq.tls.key"), e.getMessage());
    }

    @Test
    void pemAndKeyStoreTogetherFail() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.key-store", files.serverStore.toString(),
                "vidocq.tls.key-store-password", TlsFiles.PASSWORD)));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
    }

    @Test
    void anHttpsKeyWithoutKeyMaterialFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolve(Map.of("vidocq.https.port", "8443")));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void aMissingFileFailsNamingItsKey() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.dir.resolve("absent.crt").toString(),
                "vidocq.tls.key", files.serverKey.toString())));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void aPkcs1KeyIsRefusedWithTheCommandThatConvertsIt() throws Exception {
        Path pkcs1 = TlsFiles.write(files.dir.resolve("rsa.key"), TlsFiles.pem("RSA PRIVATE KEY", new byte[] {1, 2}));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", pkcs1.toString())));
        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8"), e.getMessage());
    }

    @Test
    void clientAuthRequestAndRequiredMapToWantAndNeed() {
        Map<String, String> base = Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.trust-cert", files.clientCert.toString());

        assertEquals(ClientAuth.WANT, resolve(with(base, "vidocq.tls.client-auth", "request")).orElseThrow().clientAuth());
        assertEquals(ClientAuth.NEED, resolve(with(base, "vidocq.tls.client-auth", "REQUIRED")).orElseThrow().clientAuth());
        assertEquals(ClientAuth.NONE, resolve(with(base, "vidocq.tls.client-auth", "none")).orElseThrow().clientAuth());
    }

    @Test
    void anUnknownClientAuthFailsListingTheValues() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.client-auth", "maybe")));
        assertTrue(e.getMessage().contains("none, request, required"), e.getMessage());
    }

    @Test
    void askingForAClientCertificateWithoutTrustMaterialFails() {
        // Without it, JSSE would trust the public CAs of the JDK: any certificate they issued would pass.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.client-auth", "required")));
        assertTrue(e.getMessage().contains("vidocq.tls.trust-store"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.trust-cert"), e.getMessage());
    }

    @Test
    void aTrustStoreIsAcceptedAsTrustMaterial() {
        assertEquals(ClientAuth.NEED, resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.client-auth", "required",
                "vidocq.tls.trust-store", files.clientStore.toString(),
                "vidocq.tls.trust-store-password", TlsFiles.PASSWORD)).orElseThrow().clientAuth());
    }

    @Test
    void insecureRequestsDisabledTurnsTheHttpListenerOff() {
        assertFalse(resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.http.insecure-requests", "disabled")).orElseThrow().httpEnabled());
    }

    @Test
    void insecureRequestsDisabledWithoutHttpsFails() {
        // The application would listen nowhere.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolve(Map.of("vidocq.http.insecure-requests", "disabled")));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void anUnknownInsecureRequestsValueFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolve(Map.of("vidocq.http.insecure-requests", "redirect")));
        assertTrue(e.getMessage().contains("enabled, disabled"), e.getMessage());
    }

    @Test
    void anInvalidPortFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resolve(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.https.port", "70000")));
        assertTrue(e.getMessage().contains("vidocq.https.port"), e.getMessage());
    }

    private static Optional<TlsConfiguration.Https> resolve(Map<String, String> config) {
        return TlsConfiguration.from(TestConfig.of(config), "10.0.0.7");
    }

    private static Map<String, String> with(Map<String, String> base, String key, String value) {
        Map<String, String> out = new HashMap<>(base);
        out.put(key, value);
        return out;
    }

    private static String fullText(Throwable t) {
        StringBuilder text = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            text.append(c).append('\n');
            for (Throwable s : c.getSuppressed()) {
                text.append(s).append('\n');
            }
        }
        return text.toString();
    }
}
