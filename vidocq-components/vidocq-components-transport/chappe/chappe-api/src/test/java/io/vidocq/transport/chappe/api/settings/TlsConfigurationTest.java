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
package io.vidocq.transport.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.net.ssl.SSLEngine;

import io.vidocq.transport.chappe.api.ClientAuth;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
                        "vidocq.tls.key", files.serverKey.toString()))
                .orElseThrow();

        assertEquals(8443, https.port());
        assertEquals("10.0.0.7", https.host());
        assertEquals(ClientAuth.NONE, https.clientAuth());
        assertTrue(https.httpEnabled());
        assertEquals("TLSv1.3", https.sslContext().getProtocol());
    }

    @Test
    void anEncryptedPemKeyIsReadWithItsPassword() {
        assertTrue(resolve(Map.of(
                        "vidocq.tls.cert", files.serverCert.toString(),
                        "vidocq.tls.key", files.serverEncryptedKey.toString(),
                        "vidocq.tls.key-password", TlsFiles.KEY_PASSWORD))
                .isPresent());
    }

    @Test
    void anEncryptedPemKeyWithoutItsPasswordFailsNamingTheKey() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverEncryptedKey.toString()));
        assertTrue(e.getMessage().contains("vidocq.tls.key-password"), e.getMessage());
    }

    @Test
    void aWrongKeyPasswordFailsWithoutPrintingIt() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverEncryptedKey.toString(),
                "vidocq.tls.key-password", "not-the-password-77"));
        assertTrue(e.getMessage().contains("vidocq.tls.key"), e.getMessage());
        assertFalse(fullText(e).contains("not-the-password-77"), fullText(e));
    }

    @Test
    void aPkcs12KeyStoreEnablesHttps() {
        Optional<TlsConfiguration.Https> https = resolve(Map.of(
                "vidocq.tls.key-store",
                files.serverStore.toString(),
                "vidocq.tls.key-store-password",
                TlsFiles.PASSWORD,
                "vidocq.https.port",
                "9443",
                "vidocq.https.host",
                "127.0.0.1"));

        assertEquals(9443, https.orElseThrow().port());
        assertEquals("127.0.0.1", https.orElseThrow().host());
    }

    @Test
    void aJksKeyStoreIsReadWithItsType() throws Exception {
        assertTrue(resolve(Map.of(
                        "vidocq.tls.key-store",
                        files.serverJks().toString(),
                        "vidocq.tls.key-store-type",
                        "JKS",
                        "vidocq.tls.key-store-password",
                        TlsFiles.PASSWORD))
                .isPresent());
    }

    @Test
    void aWrongKeyStorePasswordFailsWithoutPrintingIt() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.key-store",
                files.serverStore.toString(),
                "vidocq.tls.key-store-password",
                "wrong-store-secret-99"));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
        assertFalse(fullText(e).contains("wrong-store-secret-99"), fullText(e));
    }

    @Test
    void aKeyStoreWithoutPasswordFails() {
        IllegalArgumentException e = refused(Map.of("vidocq.tls.key-store", files.serverStore.toString()));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store-password"), e.getMessage());
    }

    @Test
    void aCertificateWithoutItsKeyFails() {
        IllegalArgumentException e = refused(Map.of("vidocq.tls.cert", files.serverCert.toString()));
        assertTrue(e.getMessage().contains("vidocq.tls.key"), e.getMessage());
    }

    @Test
    void pemAndKeyStoreTogetherFail() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.key-store", files.serverStore.toString(),
                "vidocq.tls.key-store-password", TlsFiles.PASSWORD));
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
    }

    @Test
    void anHttpsKeyWithoutKeyMaterialFails() {
        IllegalArgumentException e = refused(Map.of("vidocq.https.port", "8443"));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void aMissingFileFailsNamingItsKey() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.dir.resolve("absent.crt").toString(),
                "vidocq.tls.key", files.serverKey.toString()));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void aPkcs1KeyIsRefusedWithTheCommandThatConvertsIt() throws Exception {
        Path pkcs1 = TlsFiles.write(files.dir.resolve("rsa.key"), TlsFiles.pem("RSA PRIVATE KEY", new byte[] {1, 2}));
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", pkcs1.toString()));
        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8"), e.getMessage());
    }

    @Test
    void clientAuthRequestAndRequiredMapToWantAndNeed() {
        Map<String, String> base = Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.trust-cert", files.clientCert.toString());

        assertEquals(
                ClientAuth.WANT,
                resolve(with(base, "vidocq.tls.client-auth", "request"))
                        .orElseThrow()
                        .clientAuth());
        assertEquals(
                ClientAuth.NEED,
                resolve(with(base, "vidocq.tls.client-auth", "REQUIRED"))
                        .orElseThrow()
                        .clientAuth());
        assertEquals(
                ClientAuth.NONE,
                resolve(with(base, "vidocq.tls.client-auth", "none"))
                        .orElseThrow()
                        .clientAuth());
    }

    @Test
    void anUnknownClientAuthFailsListingTheValues() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.client-auth", "maybe"));
        assertTrue(e.getMessage().contains("none, request, required"), e.getMessage());
    }

    @Test
    void askingForAClientCertificateWithoutTrustMaterialFails() {
        // Without it, JSSE would trust the public CAs of the JDK: any certificate they issued would pass.
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.client-auth", "required"));
        assertTrue(e.getMessage().contains("vidocq.tls.trust-store"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.trust-cert"), e.getMessage());
    }

    @Test
    void trustMaterialWithoutClientAuthIsStillAcceptedAndAsksForNoCertificate() {
        // BUG-20261221-43: a WARNING names the keys (TlsTrustWithoutClientAuthLogTest reads it); the start goes on.
        Map<String, String> both = Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.tls.trust-cert", files.clientCert.toString(),
                "vidocq.tls.trust-store", files.clientStore.toString(),
                "vidocq.tls.trust-store-password", TlsFiles.PASSWORD);

        assertEquals(ClientAuth.NONE, resolve(both).orElseThrow().clientAuth());
        SSLEngine engine = engine(both);
        assertFalse(engine.getNeedClientAuth() || engine.getWantClientAuth(), "no certificate is asked for");
    }

    @Test
    void aTrustStoreIsAcceptedAsTrustMaterial() {
        assertEquals(
                ClientAuth.NEED,
                resolve(Map.of(
                                "vidocq.tls.cert", files.serverCert.toString(),
                                "vidocq.tls.key", files.serverKey.toString(),
                                "vidocq.tls.client-auth", "required",
                                "vidocq.tls.trust-store", files.clientStore.toString(),
                                "vidocq.tls.trust-store-password", TlsFiles.PASSWORD))
                        .orElseThrow()
                        .clientAuth());
    }

    @Test
    void insecureRequestsDisabledTurnsTheHttpListenerOff() {
        assertFalse(resolve(Map.of(
                        "vidocq.tls.cert", files.serverCert.toString(),
                        "vidocq.tls.key", files.serverKey.toString(),
                        "vidocq.http.insecure-requests", "disabled"))
                .orElseThrow()
                .httpEnabled());
    }

    @Test
    void insecureRequestsDisabledWithoutHttpsFails() {
        // The application would listen nowhere.
        IllegalArgumentException e = refused(Map.of("vidocq.http.insecure-requests", "disabled"));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void anUnknownInsecureRequestsValueFails() {
        IllegalArgumentException e = refused(Map.of("vidocq.http.insecure-requests", "sometimes"));
        assertTrue(e.getMessage().contains("enabled, redirect, disabled"), e.getMessage());
        assertTrue(e.getMessage().contains("'sometimes'"), e.getMessage());
    }

    @Test
    void insecureRequestsRedirectKeepsTheHttpListener() {
        assertTrue(resolve(Map.of(
                        "vidocq.tls.cert", files.serverCert.toString(),
                        "vidocq.tls.key", files.serverKey.toString(),
                        "vidocq.http.insecure-requests", " Redirect "))
                .orElseThrow()
                .httpEnabled());
    }

    @Test
    void insecureRequestsRedirectWithoutHttpsFails() {
        // The redirect would lead nowhere.
        IllegalArgumentException e = refused(Map.of("vidocq.http.insecure-requests", "redirect"));
        assertTrue(
                e.getMessage().contains("vidocq.http.insecure-requests=redirect has nowhere to redirect to"),
                e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void anInvalidPortFails() {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.https.port", "70000"));
        assertTrue(e.getMessage().contains("vidocq.https.port"), e.getMessage());
    }

    @Test
    void aKeyStoreOfSeveralKeyEntriesWithoutAliasFailsNamingThem() throws Exception {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.key-store",
                files.twoKeyStore().toString(),
                "vidocq.tls.key-store-password",
                TlsFiles.PASSWORD));
        assertTrue(e.getMessage().contains("vidocq.tls.key-alias"), e.getMessage());
        assertTrue(e.getMessage().contains("second, server"), e.getMessage());
    }

    @Test
    void aKeyAliasPicksTheKeyEntry() throws Exception {
        TlsConfiguration.Https https = resolve(Map.of(
                        "vidocq.tls.key-store", files.twoKeyStore().toString(),
                        "vidocq.tls.key-store-password", TlsFiles.PASSWORD,
                        "vidocq.tls.key-alias", TlsFiles.SECOND_ALIAS))
                .orElseThrow();

        assertTrue(
                TlsMaterial.describe(https.sslContext()).contains("key entry 'second'"),
                TlsMaterial.describe(https.sslContext()));
    }

    @Test
    void anUnknownKeyAliasFailsNamingTheEntries() throws Exception {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.key-store",
                files.twoKeyStore().toString(),
                "vidocq.tls.key-store-password",
                TlsFiles.PASSWORD,
                "vidocq.tls.key-alias",
                "third"));
        assertTrue(e.getMessage().contains("vidocq.tls.key-alias"), e.getMessage());
        assertTrue(e.getMessage().contains("'third'"), e.getMessage());
        assertTrue(e.getMessage().contains("second, server"), e.getMessage());
    }

    @Test
    void aKeyAliasWithPemFilesFails() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.key-alias", "server"));
        assertTrue(e.getMessage().contains("vidocq.tls.key-alias"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
    }

    @Test
    void aKeyStoreWithoutKeyEntryFails() throws Exception {
        IllegalArgumentException e = refused(Map.of(
                "vidocq.tls.key-store",
                files.certificateStore().toString(),
                "vidocq.tls.key-store-password",
                TlsFiles.PASSWORD));
        assertTrue(e.getMessage().contains("no key entry"), e.getMessage());
    }

    /** Accepted at start, then no handshake succeeded (BUG-20261205-12). */
    @ParameterizedTest
    @ValueSource(strings = {"RSA", "EC", "EdDSA"})
    void aKeyOfAnotherCertificateFailsNamingBothFiles(String algorithm) throws Exception {
        Path foreign = files.foreignKey(algorithm);

        assertNotAPair(files.serverCert, foreign);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EC", "EdDSA"})
    void aCertificateTakesItsOwnKeyAndNoOtherOfTheSameAlgorithm(String algorithm) throws Exception {
        TlsFiles.Pair pair = files.pair(algorithm);

        assertTrue(resolve(pem(pair.cert(), pair.key())).isPresent());
        assertNotAPair(pair.cert(), files.foreignKey(algorithm));
    }

    @Test
    void aKeyStoreEntryWhoseKeyIsOfAnotherCertificateFailsNamingIt() throws Exception {
        Path store = files.mismatchedStore();

        IllegalArgumentException e = refused(
                Map.of("vidocq.tls.key-store", store.toString(), "vidocq.tls.key-store-password", TlsFiles.PASSWORD));

        assertTrue(
                e.getMessage()
                        .startsWith("vidocq.tls.key-store: the private key 'server' of " + store
                                + " does not go with its certificate"),
                e.getMessage());
    }

    /** Ignored without a word (BUG-20261205-13): {@code client-authentication} left the listener open to everyone. */
    @Test
    void anUnknownTlsKeyFailsNamingItAndTheAcceptedOnes() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.client-authentication", "required"));

        assertTrue(
                e.getMessage().startsWith("vidocq.tls.client-authentication is not a key of vidocq.tls.*: "),
                e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.client-auth, "), e.getMessage());
    }

    @Test
    void anUnknownHttpsKeyFailsNamingItAndTheAcceptedOnes() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.https.prot", "9443"));

        assertEquals(
                "vidocq.https.prot is not a key of vidocq.https.*: vidocq.https.port, vidocq.https.host,"
                        + " vidocq.https.hsts.*",
                e.getMessage());
    }

    @Test
    void aMisspelledKeyMaterialKeyIsNamedAsUnknownRatherThanMissingItsCertificate() {
        IllegalArgumentException e = refused(Map.of("vidocq.tls.certificate", files.serverCert.toString()));

        assertTrue(e.getMessage().startsWith("vidocq.tls.certificate is not a key of vidocq.tls.*: "), e.getMessage());
    }

    @Test
    void anUnknownTlsKeyOfANamedListenerFails() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9443);
        TestConfig config = TestConfig.of(Map.of(
                "vidocq.chappe.listener.admin.tls.cert", files.serverCert.toString(),
                "vidocq.chappe.listener.admin.tls.key", files.serverKey.toString(),
                "vidocq.chappe.listener.admin.tls.protocol", "TLSv1.3"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, admin));
        assertTrue(
                e.getMessage().startsWith("vidocq.chappe.listener.admin.tls.protocol is not a key of "),
                e.getMessage());
    }

    private static void assertNotAPair(Path cert, Path key) {
        IllegalArgumentException e = refused(pem(cert, key));
        assertTrue(
                e.getMessage()
                        .startsWith(
                                "vidocq.tls.key: the key of " + key + " does not go with the certificate of " + cert),
                e.getMessage());
    }

    @Test
    void theProtocolsDefaultToTls13And12() {
        assertEquals(List.of("TLSv1.3", "TLSv1.2"), List.of(engine(pem()).getEnabledProtocols()));
    }

    @Test
    void theProtocolsOfTheConfigurationAreTheOnlyOnesAnEngineSpeaks() {
        SSLEngine engine = engine(with(pem(), "vidocq.tls.protocols", " TLSv1.3 "));

        assertEquals(List.of("TLSv1.3"), List.of(engine.getEnabledProtocols()));
        assertEquals(
                List.of("TLSv1.3"),
                List.of(resolve(with(pem(), "vidocq.tls.protocols", "TLSv1.3"))
                        .orElseThrow()
                        .sslContext()
                        .getDefaultSSLParameters()
                        .getProtocols()));
    }

    @Test
    void anUnknownProtocolFailsNamingTheOnesTheJdkSpeaks() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.protocols", "TLSv1.3,TLSv9"));
        assertTrue(e.getMessage().contains("vidocq.tls.protocols"), e.getMessage());
        assertTrue(e.getMessage().contains("'TLSv9'"), e.getMessage());
        assertTrue(e.getMessage().contains("TLSv1.3, TLSv1.2"), e.getMessage());
    }

    @Test
    void aProtocolTheJdkDisabledFails() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.protocols", "TLSv1.2,TLSv1.1"));
        assertTrue(e.getMessage().contains("'TLSv1.1'"), e.getMessage());
        assertTrue(e.getMessage().contains("disabled"), e.getMessage());
    }

    @Test
    void aProtocolListWithoutProtocolFails() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.protocols", " , "));
        assertTrue(e.getMessage().contains("vidocq.tls.protocols"), e.getMessage());
    }

    @Test
    void theCipherSuitesDefaultToTheOnesOfTheJdk() throws Exception {
        SSLEngine jdk = files.anonymousClient().createSSLEngine();
        jdk.setUseClientMode(false);

        assertEquals(
                List.of(jdk.getEnabledCipherSuites()), List.of(engine(pem()).getEnabledCipherSuites()));
    }

    @Test
    void theCipherSuitesOfTheConfigurationAreTheOnlyOnesAnEngineOffers() {
        SSLEngine engine = engine(with(
                pem(), "vidocq.tls.cipher-suites", "TLS_AES_256_GCM_SHA384, TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"));

        assertEquals(
                List.of("TLS_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"),
                List.of(engine.getEnabledCipherSuites()));
    }

    @Test
    void anUnknownCipherSuiteFails() {
        IllegalArgumentException e =
                refused(with(pem(), "vidocq.tls.cipher-suites", "TLS_AES_256_GCM_SHA384,TLS_NOPE"));
        assertTrue(e.getMessage().contains("vidocq.tls.cipher-suites"), e.getMessage());
        assertTrue(e.getMessage().contains("'TLS_NOPE'"), e.getMessage());
        assertTrue(e.getMessage().contains("unknown"), e.getMessage());
    }

    @Test
    void aCipherSuiteTheJdkDisabledFails() {
        IllegalArgumentException e = refused(with(pem(), "vidocq.tls.cipher-suites", "SSL_RSA_WITH_RC4_128_SHA"));
        assertTrue(e.getMessage().contains("'SSL_RSA_WITH_RC4_128_SHA'"), e.getMessage());
        assertTrue(e.getMessage().contains("disabled"), e.getMessage());
    }

    @Test
    void cipherSuitesThatFitNoneOfTheProtocolsFail() {
        Map<String, String> tls13Only = with(pem(), "vidocq.tls.protocols", "TLSv1.3");
        IllegalArgumentException e =
                refused(with(tls13Only, "vidocq.tls.cipher-suites", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"));
        assertTrue(e.getMessage().contains("vidocq.tls.cipher-suites"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.tls.protocols"), e.getMessage());

        Map<String, String> tls12Only = with(pem(), "vidocq.tls.protocols", "TLSv1.2");
        e = refused(with(tls12Only, "vidocq.tls.cipher-suites", "TLS_AES_256_GCM_SHA384"));
        assertTrue(e.getMessage().contains("TLSv1.2"), e.getMessage());
    }

    @Test
    void theContextOfAListenerGivesNoSocketFactory() {
        // A socket of the JDK's own factory would ignore the protocols and the cipher suites of the configuration.
        var context = resolve(pem()).orElseThrow().sslContext();

        assertThrows(UnsupportedOperationException.class, context::getServerSocketFactory);
        assertThrows(UnsupportedOperationException.class, context::getSocketFactory);
    }

    @Test
    void aNamedListenerTakesItsOwnKeyMaterial() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9443);
        TlsConfiguration.Https https = TlsConfiguration.ofListener(
                        TestConfig.of(Map.of(
                                "vidocq.chappe.listener.admin.tls.key-store",
                                files.serverStore.toString(),
                                "vidocq.chappe.listener.admin.tls.key-store-password",
                                TlsFiles.PASSWORD,
                                "vidocq.chappe.listener.admin.tls.client-auth",
                                "required",
                                "vidocq.chappe.listener.admin.tls.trust-cert",
                                files.clientCert.toString(),
                                "vidocq.chappe.listener.admin.tls.protocols",
                                "TLSv1.3")),
                        admin)
                .orElseThrow();

        assertEquals("127.0.0.1", https.host());
        assertEquals(9443, https.port());
        assertEquals(ClientAuth.NEED, https.clientAuth());
        assertTrue(https.httpEnabled());
        assertEquals(
                List.of("TLSv1.3"), List.of(https.sslContext().createSSLEngine().getEnabledProtocols()));
    }

    @Test
    void aNamedListenerWithoutKeyMaterialStaysPlainWhateverTheHttpsListenerHas() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9090);

        assertTrue(TlsConfiguration.ofListener(TestConfig.of(pem()), admin).isEmpty());
    }

    @Test
    void aTlsKeyOfANamedListenerWithoutKeyMaterialFails() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9090);
        TestConfig config = TestConfig.of(Map.of("vidocq.chappe.listener.admin.tls.client-auth", "required"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, admin));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.tls.client-auth"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.tls.cert"), e.getMessage());
    }

    @Test
    void aFailureOfANamedListenerNamesItsOwnKeys() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9090);
        TestConfig config =
                TestConfig.of(Map.of("vidocq.chappe.listener.admin.tls.key-store", files.serverStore.toString()));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, admin));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.tls.key-store-password"), e.getMessage());
    }

    @Test
    void theDefaultListenerTakesNoKeyMaterialOfItsOwn() {
        // Its mounts go over TLS through the https listener of vidocq.tls.*, next to it or alone.
        TlsConfiguration.Placed byDefault = new TlsConfiguration.Placed(ListenerSettings.DEFAULT, "127.0.0.1", 8080);
        TestConfig config = TestConfig.of(Map.of(
                "vidocq.chappe.listener.default.tls.cert", files.serverCert.toString(),
                "vidocq.chappe.listener.default.tls.key", files.serverKey.toString()));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, byDefault));
        assertTrue(e.getMessage().contains("vidocq.tls.cert"), e.getMessage());
    }

    @Test
    void aNamedListenerTakesItsKeyMaterialAndHstsFromEnvironmentVariables() {
        // The environment lists VIDOCQ_CHAPPE_LISTENER_ADMIN_TLS_CERT, never the dotted key: only a read finds it.
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9443);
        TestConfig config = TestConfig.ofEnvironment(Map.of(
                "VIDOCQ_CHAPPE_LISTENER_ADMIN_TLS_CERT", files.serverCert.toString(),
                "VIDOCQ_CHAPPE_LISTENER_ADMIN_TLS_KEY", files.serverKey.toString(),
                "VIDOCQ_CHAPPE_LISTENER_ADMIN_HSTS_MAX_AGE", "P365D"));

        TlsConfiguration.Https https =
                TlsConfiguration.ofListener(config, admin).orElseThrow();

        assertEquals("TLSv1.3", https.sslContext().getProtocol());
        assertEquals("max-age=31536000", https.hsts().header());
    }

    @Test
    void aTlsKeyOfANamedListenerInTheEnvironmentWithoutKeyMaterialFails() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9090);
        TestConfig config = TestConfig.ofEnvironment(
                Map.of("VIDOCQ_CHAPPE_LISTENER_ADMIN_TLS_KEY_STORE_PASSWORD", TlsFiles.PASSWORD));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, admin));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.tls.key-store-password"), e.getMessage());
        assertFalse(e.getMessage().contains(TlsFiles.PASSWORD), e.getMessage());
    }

    @Test
    void anHstsKeyOfAPlainNamedListenerInTheEnvironmentFails() {
        TlsConfiguration.Placed admin = new TlsConfiguration.Placed("admin", "127.0.0.1", 9090);
        TestConfig config = TestConfig.ofEnvironment(Map.of("VIDOCQ_CHAPPE_LISTENER_ADMIN_HSTS_MAX_AGE", "P365D"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.ofListener(config, admin));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.hsts.max-age"), e.getMessage());
    }

    @Test
    void theHttpsListenerTakesItsHstsFromEnvironmentVariables() {
        TestConfig config = TestConfig.ofEnvironment(Map.of(
                "VIDOCQ_TLS_CERT",
                files.serverCert.toString(),
                "VIDOCQ_TLS_KEY",
                files.serverKey.toString(),
                "VIDOCQ_HTTPS_HSTS_MAX_AGE",
                "P365D",
                "VIDOCQ_HTTPS_HSTS_INCLUDE_SUB_DOMAINS",
                "true"));

        TlsConfiguration.Https https = TlsConfiguration.from(config, "10.0.0.7").orElseThrow();

        assertEquals("max-age=31536000; includeSubDomains", https.hsts().header());
    }

    @Test
    void aKeyOfTheHttpsListenerInTheEnvironmentWithoutKeyMaterialFails() {
        TestConfig config = TestConfig.ofEnvironment(Map.of("VIDOCQ_TLS_CLIENT_AUTH", "required"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.from(config, "10.0.0.7"));
        assertTrue(e.getMessage().contains("vidocq.tls.client-auth"), e.getMessage());
    }

    @Test
    void anHttpsPortInTheEnvironmentWithoutKeyMaterialFails() {
        TestConfig config = TestConfig.ofEnvironment(Map.of("VIDOCQ_HTTPS_PORT", "8443"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.from(config, "10.0.0.7"));
        assertTrue(e.getMessage().startsWith("vidocq.https.port set, but no server certificate"), e.getMessage());
        assertFalse(e.getMessage().contains("8443"), e.getMessage());
    }

    @Test
    void anHttpsHostInTheEnvironmentWithoutKeyMaterialFails() {
        TestConfig config = TestConfig.ofEnvironment(Map.of("VIDOCQ_HTTPS_HOST", "192.0.2.10"));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.from(config, "10.0.0.7"));
        assertTrue(e.getMessage().startsWith("vidocq.https.host set, but no server certificate"), e.getMessage());
        assertFalse(e.getMessage().contains("192.0.2.10"), e.getMessage());
    }

    @Test
    void withoutTheDefaultListenerTheHttpsListenerStillBindsTheHttpHost() {
        // BUG-20261221-42: a list without 'default' left the HTTPS listener on every address.
        Map<String, String> config = new HashMap<>(pem());
        config.put("vidocq.chappe.listeners", "internal");
        config.put("vidocq.chappe.listener.internal.port", "9000");
        config.put("vidocq.http.host", "127.0.0.1");

        assertEquals(
                "127.0.0.1",
                ServerSettings.read(TestConfig.of(config)).https().orElseThrow().host());
    }

    @Test
    void withoutTheDefaultListenerTheHttpsListenerTakesTheLongFormOfTheDefaultHostToo() {
        Map<String, String> config = new HashMap<>(pem());
        config.put("vidocq.chappe.listeners", "internal");
        config.put("vidocq.chappe.listener.internal.port", "9000");
        config.put("vidocq.chappe.listener.default.host", "10.0.0.8");

        assertEquals(
                "10.0.0.8",
                ServerSettings.read(TestConfig.of(config)).https().orElseThrow().host());
    }

    @Test
    void theHttpsHostWinsOverTheHttpHostWithOrWithoutTheDefaultListener() {
        Map<String, String> config = new HashMap<>(pem());
        config.put("vidocq.http.host", "127.0.0.1");
        config.put("vidocq.https.host", "10.0.0.9");

        assertEquals(
                "10.0.0.9",
                ServerSettings.read(TestConfig.of(config)).https().orElseThrow().host());
        config.put("vidocq.chappe.listeners", "internal");
        config.put("vidocq.chappe.listener.internal.port", "9000");
        assertEquals(
                "10.0.0.9",
                ServerSettings.read(TestConfig.of(config)).https().orElseThrow().host());
    }

    private static Map<String, String> pem() {
        return pem(files.serverCert, files.serverKey);
    }

    private static Map<String, String> pem(Path cert, Path key) {
        return Map.of("vidocq.tls.cert", cert.toString(), "vidocq.tls.key", key.toString());
    }

    /** A server engine of the HTTPS listener of {@code config}, as Chappe creates one for a connection. */
    private static SSLEngine engine(Map<String, String> config) {
        SSLEngine engine = resolve(config).orElseThrow().sslContext().createSSLEngine();
        engine.setUseClientMode(false);
        return engine;
    }

    private static Optional<TlsConfiguration.Https> resolve(Map<String, String> config) {
        return TlsConfiguration.from(TestConfig.of(config), "10.0.0.7");
    }

    /** The failure of {@code config}, built before the call that must throw. */
    private static IllegalArgumentException refused(Map<String, String> config) {
        TestConfig built = TestConfig.of(config);
        return assertThrows(IllegalArgumentException.class, () -> TlsConfiguration.from(built, "10.0.0.7"));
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
