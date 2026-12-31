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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PBEParameterSpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Key material for the TLS tests, generated at test time with the JDK's {@code keytool} (the JDK has no public API
 * to issue a certificate) into a temporary directory: nothing is committed to the repository.
 *
 * <p>Holds a server key pair (subject alternative names {@code 127.0.0.1} and {@code localhost}) and a client key
 * pair, each as a PKCS12 key store, as PEM files (the certificate, the PKCS#8 key, the same key encrypted), and the
 * contexts a client needs to trust the server and present its certificate.
 */
final class TlsFiles {

    static final String PASSWORD = "store-secret-1";
    static final String KEY_PASSWORD = "key-secret-2";
    static final String CLIENT_DN = "CN=client, OU=Tests, O=Vidocq";

    private static final long KEYTOOL_TIMEOUT_SECONDS = 60;

    final Path dir;
    final Path serverStore;
    final Path serverCert;
    final Path serverKey;
    final Path serverEncryptedKey;
    final Path clientStore;
    final Path clientCert;
    final X509Certificate serverCertificate;
    final X509Certificate clientCertificate;

    private TlsFiles(Path dir) throws Exception {
        this.dir = dir;
        serverStore = dir.resolve("server.p12");
        clientStore = dir.resolve("client.p12");
        keytool(
                "-genkeypair",
                "-alias",
                "server",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-dname",
                "CN=localhost, O=Vidocq",
                "-ext",
                "san=ip:127.0.0.1,dns:localhost",
                "-storetype",
                "PKCS12",
                "-keystore",
                serverStore.toString(),
                "-storepass",
                PASSWORD,
                "-keypass",
                PASSWORD);
        keytool(
                "-genkeypair",
                "-alias",
                "client",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-validity",
                "2",
                "-dname",
                CLIENT_DN,
                "-storetype",
                "PKCS12",
                "-keystore",
                clientStore.toString(),
                "-storepass",
                PASSWORD,
                "-keypass",
                PASSWORD);
        KeyStore server = load(serverStore);
        serverCertificate = (X509Certificate) server.getCertificate("server");
        PrivateKey key = (PrivateKey) server.getKey("server", PASSWORD.toCharArray());
        serverCert = write(dir.resolve("server.crt"), pem("CERTIFICATE", serverCertificate.getEncoded()));
        serverKey = write(dir.resolve("server.key"), pem("PRIVATE KEY", key.getEncoded()));
        serverEncryptedKey = write(
                dir.resolve("server-encrypted.key"),
                pem("ENCRYPTED PRIVATE KEY", encrypt(key.getEncoded(), KEY_PASSWORD.toCharArray())));
        clientCertificate = (X509Certificate) load(clientStore).getCertificate("client");
        clientCert = write(dir.resolve("client.crt"), pem("CERTIFICATE", clientCertificate.getEncoded()));
    }

    /** Generates the material into a new temporary directory. */
    static TlsFiles generate() throws Exception {
        return new TlsFiles(Files.createTempDirectory("vidocq-tls-"));
    }

    /** A client context that trusts the server certificate and presents no certificate. */
    SSLContext anonymousClient() throws GeneralSecurityException {
        return client(null, serverCertificate);
    }

    /** A client context that trusts {@code certificate} alone and presents no certificate. */
    SSLContext clientTrusting(X509Certificate certificate) throws GeneralSecurityException {
        return client(null, certificate);
    }

    /** A client context that trusts the server certificate and presents the client certificate. */
    SSLContext certifiedClient() throws GeneralSecurityException, IOException {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(clientStore), PASSWORD.toCharArray());
        return client(kmf, serverCertificate);
    }

    private static SSLContext client(KeyManagerFactory keys, X509Certificate server) throws GeneralSecurityException {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        try {
            trusted.load(null, null);
        } catch (IOException e) {
            throw new GeneralSecurityException(e);
        }
        trusted.setCertificateEntry("server", server);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys == null ? null : keys.getKeyManagers(), tmf.getTrustManagers(), null);
        return context;
    }

    /** Deletes the directory and what it holds. */
    void delete() throws IOException {
        try (var files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(dir);
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    static Path write(Path file, String content) throws IOException {
        return Files.writeString(file, content, StandardCharsets.US_ASCII);
    }

    /** The DER of the PBES2 object identifier, 1.2.840.113549.1.5.13. */
    private static final byte[] PBES2_OID = {
        0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x05, 0x0d
    };

    /**
     * {@code pkcs8} encrypted as {@code openssl pkcs8 -topk8 -v2 aes-256-cbc} does: PBES2, PBKDF2 and AES. The JDK
     * reads that form but cannot write it ({@code EncryptedPrivateKeyInfo} has no PBES2 name), so the DER is written
     * here: {@code SEQUENCE { SEQUENCE { PBES2, params }, OCTET STRING }}.
     */
    private static byte[] encrypt(byte[] pkcs8, char[] password) throws GeneralSecurityException, IOException {
        String algorithm = "PBEWithHmacSHA256AndAES_256";
        byte[] salt = new byte[16];
        SecureRandom random = new SecureRandom();
        random.nextBytes(salt);
        byte[] iv = new byte[16];
        random.nextBytes(iv);
        var spec = new PBEParameterSpec(salt, 10_000, new IvParameterSpec(iv));
        var secret = SecretKeyFactory.getInstance(algorithm).generateSecret(new PBEKeySpec(password));
        Cipher cipher = Cipher.getInstance(algorithm);
        cipher.init(Cipher.ENCRYPT_MODE, secret, spec);
        byte[] encrypted = cipher.doFinal(pkcs8);
        byte[] parameters = cipher.getParameters().getEncoded();
        byte[] algorithmId = der(0x30, concat(PBES2_OID, parameters));
        return der(0x30, concat(algorithmId, der(0x04, encrypted)));
    }

    /** A DER element of {@code tag} holding {@code content}, its length in short or long form. */
    private static byte[] der(int tag, byte[] content) {
        int length = content.length;
        byte[] header;
        if (length < 0x80) {
            header = new byte[] {(byte) tag, (byte) length};
        } else if (length < 0x100) {
            header = new byte[] {(byte) tag, (byte) 0x81, (byte) length};
        } else {
            header = new byte[] {(byte) tag, (byte) 0x82, (byte) (length >> 8), (byte) length};
        }
        return concat(header, content);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static KeyStore load(Path file) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    /** Runs the {@code keytool} of the JDK running the tests, bounded in time. */
    private static void keytool(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
                .start();
        byte[] output;
        try (InputStream in = process.getInputStream()) {
            output = in.readAllBytes();
        }
        if (!process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("keytool did not finish in " + KEYTOOL_TIMEOUT_SECONDS + " s");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + new String(output, StandardCharsets.UTF_8));
        }
    }

    private static java.io.File nullDevice() {
        return new java.io.File(System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null");
    }

    /** Copies the server key store as a JKS one, for the key store type key. */
    Path serverJks() throws Exception {
        Path jks = dir.resolve("server.jks");
        keytool(
                "-importkeystore",
                "-srckeystore",
                serverStore.toString(),
                "-srcstoretype",
                "PKCS12",
                "-srcstorepass",
                PASSWORD,
                "-destkeystore",
                jks.toString(),
                "-deststoretype",
                "JKS",
                "-deststorepass",
                PASSWORD,
                "-destkeypass",
                PASSWORD,
                "-noprompt");
        return jks;
    }

    /** The alias of the key entry {@link #twoKeyStore()} adds to the one of the server, {@code server}. */
    static final String SECOND_ALIAS = "second";

    /**
     * A copy of the server key store with a second key entry, {@value #SECOND_ALIAS}, of another certificate for the
     * same addresses. Written once.
     */
    Path twoKeyStore() throws Exception {
        Path two = dir.resolve("two-keys.p12");
        if (!Files.exists(two)) {
            Files.copy(serverStore, two);
            keytool(
                    "-genkeypair",
                    "-alias",
                    SECOND_ALIAS,
                    "-keyalg",
                    "EC",
                    "-groupname",
                    "secp256r1",
                    "-validity",
                    "2",
                    "-dname",
                    "CN=second, O=Vidocq",
                    "-ext",
                    "san=ip:127.0.0.1,dns:localhost",
                    "-storetype",
                    "PKCS12",
                    "-keystore",
                    two.toString(),
                    "-storepass",
                    PASSWORD,
                    "-keypass",
                    PASSWORD);
        }
        return two;
    }

    /** The certificate of the {@value #SECOND_ALIAS} entry of {@link #twoKeyStore()}. */
    X509Certificate secondCertificate() throws Exception {
        return (X509Certificate) load(twoKeyStore()).getCertificate(SECOND_ALIAS);
    }

    /** The PKCS#8 file of a new key pair of {@code algorithm}, which belongs to no certificate of this directory. */
    Path foreignKey(String algorithm) throws Exception {
        return write(
                dir.resolve("foreign-" + algorithm + ".key"),
                pem("PRIVATE KEY", newKey(algorithm).getEncoded()));
    }

    /** A key store whose {@code server} entry holds the server certificate and the key of another one. */
    Path mismatchedStore() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("server", newKey("RSA"), PASSWORD.toCharArray(), new Certificate[] {serverCertificate});
        Path file = dir.resolve("mismatched.p12");
        try (OutputStream out = Files.newOutputStream(file)) {
            store.store(out, PASSWORD.toCharArray());
        }
        return file;
    }

    /** A PEM certificate of a new key pair of {@code algorithm}, and its key. */
    Pair pair(String algorithm) throws Exception {
        Path file = dir.resolve(algorithm + ".p12");
        keytool(
                "-genkeypair",
                "-alias",
                "pair",
                "-keyalg",
                algorithm,
                "-validity",
                "2",
                "-dname",
                "CN=" + algorithm,
                "-storetype",
                "PKCS12",
                "-keystore",
                file.toString(),
                "-storepass",
                PASSWORD,
                "-keypass",
                PASSWORD);
        KeyStore store = load(file);
        return new Pair(
                write(
                        dir.resolve(algorithm + ".crt"),
                        pem("CERTIFICATE", store.getCertificate("pair").getEncoded())),
                write(
                        dir.resolve(algorithm + ".key"),
                        pem(
                                "PRIVATE KEY",
                                store.getKey("pair", PASSWORD.toCharArray()).getEncoded())));
    }

    record Pair(Path cert, Path key) {}

    private static PrivateKey newKey(String algorithm) throws GeneralSecurityException {
        return KeyPairGenerator.getInstance(algorithm).generateKeyPair().getPrivate();
    }

    /** A key store that holds the server certificate and no key. */
    Path certificateStore() throws Exception {
        Path store = dir.resolve("certificates.p12");
        if (!Files.exists(store)) {
            keytool(
                    "-importcert",
                    "-alias",
                    "server",
                    "-file",
                    serverCert.toString(),
                    "-storetype",
                    "PKCS12",
                    "-keystore",
                    store.toString(),
                    "-storepass",
                    PASSWORD,
                    "-noprompt");
        }
        return store;
    }
}
