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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The self-signed certificate of the dev mode: the DER the tooling encodes itself is read back by the JDK's own
 * X.509 parser, checked field by field, and served over a real TLS handshake.
 */
class SelfSignedCertificateTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:15:30Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void theJdkReadsTheCertificateAndItsOwnKeySignedIt() throws Exception {
        KeyPair keys = SelfSignedCertificate.keyPair();
        byte[] der = SelfSignedCertificate.encode(keys, NOW, NOW.plus(Duration.ofDays(365)));

        X509Certificate certificate = parse(der);

        assertArrayEquals(der, certificate.getEncoded(), "the JDK re-encodes it to the same bytes: it is DER");
        certificate.verify(keys.getPublic());
        assertEquals(3, certificate.getVersion());
        assertEquals("SHA256withECDSA", certificate.getSigAlgName());
        assertEquals("CN=localhost,O=Vidocq dev mode", certificate.getSubjectX500Principal().getName());
        assertEquals(certificate.getSubjectX500Principal(), certificate.getIssuerX500Principal());
        assertEquals(keys.getPublic(), certificate.getPublicKey());
        assertEquals(NOW, certificate.getNotBefore().toInstant());
        assertEquals(NOW.plus(Duration.ofDays(365)), certificate.getNotAfter().toInstant());
        assertEquals(1, certificate.getSerialNumber().signum());
        assertEquals(127, certificate.getSerialNumber().bitLength(), "sixteen bytes, the top bit clear");
    }

    @Test
    void itIsATlsServerCertificateForLocalhostAndNoAuthority() throws Exception {
        X509Certificate certificate = parse(SelfSignedCertificate.encode(SelfSignedCertificate.keyPair(), NOW,
                NOW.plus(Duration.ofDays(1))));

        assertEquals(-1, certificate.getBasicConstraints(), "not a CA");
        boolean[] usage = certificate.getKeyUsage();
        assertTrue(usage[0], "digitalSignature");
        for (int i = 1; i < usage.length; i++) {
            assertFalse(usage[i], "key usage bit " + i);
        }
        assertEquals(List.of("1.3.6.1.5.5.7.3.1"), certificate.getExtendedKeyUsage(), "serverAuth");
        assertEquals(Set.of(List.of(2, "localhost"), List.of(7, "127.0.0.1"), List.of(7, "0:0:0:0:0:0:0:1")),
                Set.copyOf(certificate.getSubjectAlternativeNames()));
        assertEquals(Set.of("2.5.29.19", "2.5.29.15"), certificate.getCriticalExtensionOIDs());
        assertEquals(Set.of("2.5.29.37", "2.5.29.17"), certificate.getNonCriticalExtensionOIDs());
    }

    @Test
    void twoCertificatesHaveTwoSerialNumbers() throws Exception {
        KeyPair keys = SelfSignedCertificate.keyPair();
        Instant end = NOW.plus(Duration.ofDays(1));

        assertNotEquals(parse(SelfSignedCertificate.encode(keys, NOW, end)).getSerialNumber(),
                parse(SelfSignedCertificate.encode(keys, NOW, end)).getSerialNumber());
    }

    @Test
    void aDateFrom2050IsAGeneralizedTime() throws Exception {
        assertEquals("170d3439313233313233353935395a",
                HexFormat.of().formatHex(SelfSignedCertificate.time(Instant.parse("2049-12-31T23:59:59Z"))));
        assertEquals("180f32303530303130313030303030305a",
                HexFormat.of().formatHex(SelfSignedCertificate.time(Instant.parse("2050-01-01T00:00:00Z"))));

        Instant far = Instant.parse("2051-03-04T05:06:07Z");
        X509Certificate certificate = parse(SelfSignedCertificate.encode(SelfSignedCertificate.keyPair(), NOW, far));
        assertEquals(far, certificate.getNotAfter().toInstant());
    }

    @Test
    void derLengthsTakeTheirShortestForm() {
        assertEquals("3000", hex(SelfSignedCertificate.der(0x30)));
        assertEquals("047f00", hex(SelfSignedCertificate.der(0x04, new byte[0x7f])).substring(0, 6));
        assertEquals("048180", hex(SelfSignedCertificate.der(0x04, new byte[0x80])).substring(0, 6));
        assertEquals("0481ff", hex(SelfSignedCertificate.der(0x04, new byte[0xff])).substring(0, 6));
        assertEquals("04820100", hex(SelfSignedCertificate.der(0x04, new byte[0x100])).substring(0, 8));
        assertEquals("0483010000", hex(SelfSignedCertificate.der(0x04, new byte[0x10000])).substring(0, 10));
        assertEquals(4 + 0x100, SelfSignedCertificate.der(0x04, new byte[0x80], new byte[0x80]).length,
                "the parts one after the other, under one length");
    }

    @Test
    void objectIdentifiersAreEncodedInBase128() {
        assertEquals("2a8648ce3d040302", hex(SelfSignedCertificate.oid(1, 2, 840, 10045, 4, 3, 2)));
        assertEquals("550403", hex(SelfSignedCertificate.oid(2, 5, 4, 3)));
        assertEquals("2b0601040182371502", hex(SelfSignedCertificate.oid(1, 3, 6, 1, 4, 1, 311, 21, 2)));
        assertEquals("2a8f7f", hex(SelfSignedCertificate.oid(1, 2, 2047)));
        assertEquals("2a818000", hex(SelfSignedCertificate.oid(1, 2, 16384)));
    }

    @Test
    void theFilesAreAPemCertificateAndItsPkcs8Key() throws Exception {
        SelfSignedCertificate.PemFiles files = SelfSignedCertificate.in(dir.resolve("tls"), CLOCK);

        assertTrue(files.generated());
        assertEquals(dir.resolve("tls").resolve("localhost-cert.pem"), files.certificate());
        assertEquals(dir.resolve("tls").resolve("localhost-key.pem"), files.key());
        X509Certificate certificate = read(files.certificate());
        assertEquals(NOW.minusSeconds(60), certificate.getNotBefore().toInstant());
        assertEquals(NOW.plus(SelfSignedCertificate.VALIDITY), certificate.getNotAfter().toInstant());

        PrivateKey key = readKey(files.key());
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(new byte[] {1, 2, 3});
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(new byte[] {1, 2, 3});
        assertTrue(verifier.verify(signer.sign()), "the key of the file is the key of the certificate");
    }

    @Test
    void thePrivateKeyIsForItsOwnerAlone() throws Exception {
        SelfSignedCertificate.PemFiles files = SelfSignedCertificate.in(dir, CLOCK);

        if (Files.getFileStore(files.key()).supportsFileAttributeView("posix")) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(files.key()));
        }
    }

    @Test
    void aValidCertificateIsKeptFromOneSessionToTheNext() throws Exception {
        SelfSignedCertificate.PemFiles first = SelfSignedCertificate.in(dir, CLOCK);
        byte[] certificate = Files.readAllBytes(first.certificate());

        Clock later = Clock.fixed(NOW.plus(SelfSignedCertificate.VALIDITY).minus(SelfSignedCertificate.RENEW_BEFORE)
                .minus(Duration.ofDays(1)), ZoneOffset.UTC);
        SelfSignedCertificate.PemFiles second = SelfSignedCertificate.in(dir, later);

        assertFalse(second.generated());
        assertArrayEquals(certificate, Files.readAllBytes(second.certificate()));
    }

    @Test
    void aCertificateAboutToExpireIsReplaced() throws Exception {
        SelfSignedCertificate.PemFiles first = SelfSignedCertificate.in(dir, CLOCK);
        String certificate = Files.readString(first.certificate());
        String key = Files.readString(first.key());

        Instant later = NOW.plus(SelfSignedCertificate.VALIDITY).minus(Duration.ofDays(29));
        SelfSignedCertificate.PemFiles renewed = SelfSignedCertificate.in(dir, Clock.fixed(later, ZoneOffset.UTC));

        assertTrue(renewed.generated());
        assertNotEquals(certificate, Files.readString(renewed.certificate()));
        assertNotEquals(key, Files.readString(renewed.key()), "a new key with the new certificate");
        assertEquals(later.plus(SelfSignedCertificate.VALIDITY), read(renewed.certificate()).getNotAfter().toInstant());
    }

    @Test
    void aCertificateOfTheFutureIsReplaced() {
        SelfSignedCertificate.in(dir, CLOCK);

        // The clock went back, or the files come from another machine: not valid yet.
        assertTrue(SelfSignedCertificate.in(dir, Clock.fixed(NOW.minus(Duration.ofDays(2)), ZoneOffset.UTC))
                .generated());
    }

    @Test
    void anUnreadableCertificateOrAMissingKeyIsReplaced() throws Exception {
        SelfSignedCertificate.PemFiles files = SelfSignedCertificate.in(dir);
        assertTrue(files.generated());
        Files.writeString(files.certificate(), "not a certificate");
        assertTrue(SelfSignedCertificate.in(dir).generated());

        Files.delete(files.key());
        assertTrue(SelfSignedCertificate.in(dir).generated());
        assertFalse(SelfSignedCertificate.in(dir).generated(), "the real clock finds it valid");
    }

    @Test
    void aTlsClientThatTrustsItReachesLocalhostAndTheLoopbackAddress() throws Exception {
        SelfSignedCertificate.PemFiles files = SelfSignedCertificate.in(dir);
        X509Certificate certificate = read(files.certificate());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", readKey(files.key()), new char[0], new Certificate[] {certificate});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, new char[0]);
        SSLContext server = SSLContext.getInstance("TLSv1.3");
        server.init(keyManagers.getKeyManagers(), null, null);

        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("dev", certificate);
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trusted);
        SSLContext client = SSLContext.getInstance("TLSv1.3");
        client.init(null, trustManagers.getTrustManagers(), null);

        for (String host : List.of("localhost", "127.0.0.1")) {
            assertEquals("TLSv1.3", handshake(server, client, host), host);
        }
    }

    /**
     * One handshake with {@code host}, the name checked against the certificate as an HTTPS client does, and one
     * byte each way; the protocol agreed.
     */
    private static String handshake(SSLContext server, SSLContext client, String host) throws Exception {
        InetAddress address = InetAddress.getByName(host);
        try (SSLServerSocket listening = (SSLServerSocket) server.getServerSocketFactory()
                .createServerSocket(0, 1, address)) {
            CompletableFuture<Integer> served = CompletableFuture.supplyAsync(() -> {
                try (SSLSocket accepted = (SSLSocket) listening.accept()) {
                    int read = accepted.getInputStream().read();
                    accepted.getOutputStream().write(read + 1);
                    return read;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            try (SSLSocket socket = (SSLSocket) client.getSocketFactory()
                    .createSocket(host, listening.getLocalPort())) {
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                socket.setSoTimeout(10_000);
                socket.startHandshake();
                OutputStream out = socket.getOutputStream();
                out.write(41);
                out.flush();
                assertEquals(42, socket.getInputStream().read());
                assertEquals(41, served.get(10, TimeUnit.SECONDS));
                return socket.getSession().getProtocol();
            }
        }
    }

    private static X509Certificate parse(byte[] der) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static X509Certificate read(Path pem) throws Exception {
        try (InputStream in = Files.newInputStream(pem)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static PrivateKey readKey(Path pem) throws Exception {
        String text = Files.readString(pem, StandardCharsets.US_ASCII);
        assertTrue(text.startsWith("-----BEGIN PRIVATE KEY-----\n"), text.substring(0, 30));
        assertTrue(text.endsWith("-----END PRIVATE KEY-----\n"));
        byte[] der = Base64.getMimeDecoder().decode(text.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", ""));
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
