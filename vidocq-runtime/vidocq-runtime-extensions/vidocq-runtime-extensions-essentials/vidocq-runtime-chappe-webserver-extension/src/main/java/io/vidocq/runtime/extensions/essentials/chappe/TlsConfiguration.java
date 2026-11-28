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
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/**
 * The HTTPS listener of the configuration: {@code vidocq.https.*} and {@code vidocq.tls.*}, read into an
 * {@link SSLContext} with the JDK alone.
 *
 * <p>The listener exists when the configuration gives the server's key material, either a PEM certificate chain and
 * its PKCS#8 key ({@value #CERT}, {@value #KEY}, and {@value #KEY_PASSWORD} for an encrypted key), or a key store
 * ({@value #KEY_STORE}, {@value #KEY_STORE_PASSWORD}, {@value #KEY_STORE_TYPE}). Every other key of the two
 * namespaces needs that material: set alone, it fails the start rather than doing nothing.
 *
 * <p>A message of a failure names keys and files, never the value of a password. The passwords are read into
 * arrays wiped once used; the configuration itself still holds them as strings.
 */
final class TlsConfiguration {

    static final String HTTPS_PREFIX = "vidocq.https.";
    static final String TLS_PREFIX = "vidocq.tls.";
    static final String HTTPS_PORT = "vidocq.https.port";
    static final String HTTPS_HOST = "vidocq.https.host";
    static final String CERT = "vidocq.tls.cert";
    static final String KEY = "vidocq.tls.key";
    static final String KEY_PASSWORD = "vidocq.tls.key-password";
    static final String KEY_STORE = "vidocq.tls.key-store";
    static final String KEY_STORE_PASSWORD = "vidocq.tls.key-store-password";
    static final String KEY_STORE_TYPE = "vidocq.tls.key-store-type";
    static final String TRUST_CERT = "vidocq.tls.trust-cert";
    static final String TRUST_STORE = "vidocq.tls.trust-store";
    static final String TRUST_STORE_PASSWORD = "vidocq.tls.trust-store-password";
    static final String TRUST_STORE_TYPE = "vidocq.tls.trust-store-type";
    static final String CLIENT_AUTH = "vidocq.tls.client-auth";
    static final String INSECURE_REQUESTS = "vidocq.http.insecure-requests";

    /** The port of the HTTPS listener when {@value #HTTPS_PORT} is not set. */
    static final int DEFAULT_PORT = 8443;

    private static final String DEFAULT_STORE_TYPE = "PKCS12";
    /** The algorithms a PKCS#8 key may be of, tried in turn: PKCS#8 names it by an OID the JDK does not map back. */
    private static final List<String> KEY_ALGORITHMS = List.of("RSA", "EC", "EdDSA", "RSASSA-PSS");

    /**
     * The HTTPS listener to start.
     *
     * @param host        the address it binds
     * @param port        its port, {@code 0} for a free one
     * @param sslContext  the server's key material, and the trust material that checks a client certificate
     * @param clientAuth  whether a client is asked for a certificate
     * @param httpEnabled {@code false} when {@value #INSECURE_REQUESTS} is {@code disabled}: no plain HTTP listener
     */
    record Https(String host, int port, SSLContext sslContext, ClientAuth clientAuth, boolean httpEnabled) {}

    private TlsConfiguration() {}

    /**
     * Reads the HTTPS listener of {@code config}.
     *
     * @param httpHost the host of the HTTP listener, which the HTTPS one binds when {@value #HTTPS_HOST} is not set
     * @return the listener, empty when the configuration gives no key material
     * @throws IllegalArgumentException when a key is invalid, a file cannot be read, a password is wrong, or a key
     *         is set that needs key material the configuration does not give
     */
    static Optional<Https> from(VidocqConfig config, String httpHost) {
        boolean httpEnabled = httpEnabled(config);
        Optional<String> cert = value(config, CERT);
        Optional<String> key = value(config, KEY);
        Optional<String> keyStore = value(config, KEY_STORE);
        if (cert.isEmpty() && key.isEmpty() && keyStore.isEmpty()) {
            checkNothingNeedsKeyMaterial(config, httpEnabled);
            return Optional.empty();
        }
        if (keyStore.isPresent() && (cert.isPresent() || key.isPresent())) {
            throw new IllegalArgumentException("set either " + CERT + " and " + KEY + ", or " + KEY_STORE
                    + ", not both");
        }
        if (keyStore.isEmpty() && (cert.isEmpty() || key.isEmpty())) {
            throw new IllegalArgumentException(CERT + " and " + KEY + " go together: set both, the PEM certificate"
                    + " chain and its private key");
        }
        KeyManagerFactory keys = keyStore.isPresent()
                ? keyManagers(storeFromKeys(config, KEY_STORE, KEY_STORE_PASSWORD, KEY_STORE_TYPE), config)
                : pemKeyManagers(config, cert.orElseThrow(), key.orElseThrow());
        ClientAuth clientAuth = clientAuth(config);
        Optional<TrustManager[]> trust = trustManagers(config);
        if (clientAuth != ClientAuth.NONE && trust.isEmpty()) {
            // A null trust manager array falls back to the JDK's cacerts: any certificate a public CA issued would pass.
            throw new IllegalArgumentException(CLIENT_AUTH + "=" + value(config, CLIENT_AUTH).orElseThrow()
                    + " needs the certificates a client may present, or their CA: set " + TRUST_STORE + " or "
                    + TRUST_CERT);
        }
        SSLContext context;
        try {
            // TLSv1.3 negotiates TLS 1.3 or 1.2, never an older version, whatever the JDK's security properties say.
            context = SSLContext.getInstance("TLSv1.3");
            // No trust material: no client certificate is asked for, and the JDK's default is never consulted.
            context.init(keys.getKeyManagers(), trust.orElse(null), null);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("cannot build the TLS context of the HTTPS listener: " + e.getMessage(), e);
        }
        String host = value(config, HTTPS_HOST).orElse(httpHost);
        return Optional.of(new Https(host, port(config), context, clientAuth, httpEnabled));
    }

    /**
     * Without key material, fails when the configuration still asks for something of the HTTPS listener: a key of
     * its namespaces, or no plain HTTP listener.
     */
    private static void checkNothingNeedsKeyMaterial(VidocqConfig config, boolean httpEnabled) {
        List<String> orphans = orphanKeys(config);
        if (!orphans.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", orphans) + " set, but no server certificate: set "
                    + CERT + " and " + KEY + ", or " + KEY_STORE + ", to start the HTTPS listener");
        }
        if (!httpEnabled) {
            throw new IllegalArgumentException(INSECURE_REQUESTS + "=disabled leaves no listener: set " + CERT
                    + " and " + KEY + ", or " + KEY_STORE + ", to start the HTTPS listener");
        }
    }

    /** The keys of the two namespaces that are set, which do nothing without key material. */
    private static List<String> orphanKeys(VidocqConfig config) {
        List<String> set = new ArrayList<>();
        for (String name : config.getPropertyNames()) {
            if ((name.startsWith(HTTPS_PREFIX) || name.startsWith(TLS_PREFIX)) && value(config, name).isPresent()) {
                set.add(name);
            }
        }
        set.sort(null);
        return set;
    }

    private static boolean httpEnabled(VidocqConfig config) {
        return switch (value(config, INSECURE_REQUESTS).orElse("enabled").toLowerCase(Locale.ROOT)) {
            case "enabled" -> true;
            case "disabled" -> false;
            default -> throw new IllegalArgumentException(INSECURE_REQUESTS + " is one of enabled, disabled, got '"
                    + value(config, INSECURE_REQUESTS).orElseThrow() + "'");
        };
    }

    private static ClientAuth clientAuth(VidocqConfig config) {
        Optional<String> raw = value(config, CLIENT_AUTH);
        return switch (raw.orElse("none").toLowerCase(Locale.ROOT)) {
            case "none" -> ClientAuth.NONE;
            case "request" -> ClientAuth.WANT;
            case "required" -> ClientAuth.NEED;
            default -> throw new IllegalArgumentException(CLIENT_AUTH + " is one of none, request, required, got '"
                    + raw.orElseThrow() + "'");
        };
    }

    private static int port(VidocqConfig config) {
        Optional<String> raw = value(config, HTTPS_PORT);
        if (raw.isEmpty()) {
            return DEFAULT_PORT;
        }
        try {
            int port = Integer.parseInt(raw.get());
            if (port >= 0 && port <= 65_535) {
                return port;
            }
        } catch (NumberFormatException _) {
            // reported below
        }
        throw new IllegalArgumentException(HTTPS_PORT + " must be a port, 0 to 65535, got '" + raw.get() + "'");
    }

    /** The key managers of a PEM certificate chain and its PKCS#8 key, through an in-memory key store. */
    private static KeyManagerFactory pemKeyManagers(VidocqConfig config, String cert, String key) {
        List<Certificate> chain = certificates(CERT, cert);
        if (chain.isEmpty()) {
            throw new IllegalArgumentException(CERT + ": " + cert + " holds no certificate");
        }
        PrivateKey privateKey = privateKey(config, key);
        char[] protection = new char[0];
        try {
            KeyStore store = emptyStore();
            store.setKeyEntry("vidocq", privateKey, protection, chain.toArray(Certificate[]::new));
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, protection);
            return factory;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(KEY + ": the key of " + key + " does not go with the certificate of "
                    + cert + ": " + e.getMessage(), e);
        }
    }

    private static KeyManagerFactory keyManagers(Store store, VidocqConfig config) {
        char[] password = value(config, KEY_STORE_PASSWORD).map(String::toCharArray).orElseThrow();
        try {
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store.keyStore(), password);
            return factory;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(KEY_STORE + ": cannot read the private key of " + store.file()
                    + " with " + KEY_STORE_PASSWORD + " (a key protected by another password is not supported)", e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** The trust managers that check a client certificate, empty when the configuration gives none. */
    private static Optional<TrustManager[]> trustManagers(VidocqConfig config) {
        Optional<String> trustStore = value(config, TRUST_STORE);
        Optional<String> trustCert = value(config, TRUST_CERT);
        if (trustStore.isEmpty() && trustCert.isEmpty()) {
            if (value(config, TRUST_STORE_PASSWORD).isPresent() || value(config, TRUST_STORE_TYPE).isPresent()) {
                throw new IllegalArgumentException(TRUST_STORE_PASSWORD + " and " + TRUST_STORE_TYPE + " need "
                        + TRUST_STORE);
            }
            return Optional.empty();
        }
        KeyStore trusted = trustStore.isPresent()
                ? storeFromKeys(config, TRUST_STORE, TRUST_STORE_PASSWORD, TRUST_STORE_TYPE).keyStore()
                : emptyStore();
        trustCert.ifPresent(files -> trust(trusted, files));
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trusted);
            return Optional.of(factory.getTrustManagers());
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("cannot read the trust material of " + TRUST_STORE + "/" + TRUST_CERT
                    + ": " + e.getMessage(), e);
        }
    }

    /** Adds to {@code trusted} the certificates of {@code files}, comma-separated. */
    private static void trust(KeyStore trusted, String files) {
        int i = 0;
        for (String raw : files.split(",", -1)) {
            String file = raw.trim();
            if (file.isEmpty()) continue;
            for (Certificate c : certificates(TRUST_CERT, file)) {
                try {
                    trusted.setCertificateEntry("vidocq-trusted-" + i++, c);
                } catch (GeneralSecurityException e) {
                    throw new IllegalArgumentException(TRUST_CERT + ": cannot trust a certificate of " + file + ": "
                            + e.getMessage(), e);
                }
            }
        }
    }

    private record Store(String file, KeyStore keyStore) {}

    /** The key store a file key, its password key and its type key name. */
    private static Store storeFromKeys(VidocqConfig config, String fileKey, String passwordKey, String typeKey) {
        String file = value(config, fileKey).orElseThrow();
        String type = value(config, typeKey).orElse(DEFAULT_STORE_TYPE);
        char[] password = value(config, passwordKey).map(String::toCharArray).orElseThrow(
                () -> new IllegalArgumentException(fileKey + " needs its password: set " + passwordKey));
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            KeyStore store = KeyStore.getInstance(type);
            store.load(in, password);
            return new Store(file, store);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(fileKey + ": no file " + file);
        } catch (java.security.KeyStoreException e) {
            throw new IllegalArgumentException(typeKey + ": unknown key store type '" + type + "'", e);
        } catch (IOException | GeneralSecurityException e) {
            // A wrong password and a damaged file both land here; the JDK's message names neither the password.
            throw new IllegalArgumentException(fileKey + ": cannot read " + file + " as a " + type
                    + " key store with " + passwordKey + " (wrong password, wrong type or damaged file)", e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static KeyStore emptyStore() {
        try {
            KeyStore store = KeyStore.getInstance(DEFAULT_STORE_TYPE);
            store.load(null, null);
            return store;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("the JDK has no " + DEFAULT_STORE_TYPE + " key store", e);
        }
    }

    /** The X.509 certificates of a PEM (or DER) file, in file order. */
    private static List<Certificate> certificates(String key, String file) {
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            Collection<? extends Certificate> read = CertificateFactory.getInstance("X.509").generateCertificates(in);
            return List.copyOf(read);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(key + ": no file " + file);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException(key + ": cannot read the certificates of " + file + ": "
                    + e.getMessage(), e);
        }
    }

    /** The PKCS#8 private key of a PEM file, decrypted with {@value #KEY_PASSWORD} when it is encrypted. */
    private static PrivateKey privateKey(VidocqConfig config, String file) {
        String pem;
        try {
            pem = Files.readString(Path.of(file), StandardCharsets.US_ASCII);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(KEY + ": no file " + file);
        } catch (IOException e) {
            throw new IllegalArgumentException(KEY + ": cannot read " + file + ": " + e.getMessage(), e);
        }
        Optional<byte[]> plain = pemBlock(pem, "PRIVATE KEY");
        if (plain.isPresent()) {
            return decode(file, new PKCS8EncodedKeySpec(plain.get()));
        }
        Optional<byte[]> encrypted = pemBlock(pem, "ENCRYPTED PRIVATE KEY");
        if (encrypted.isPresent()) {
            return decode(file, decrypt(config, file, encrypted.get()));
        }
        if (pem.contains("-----BEGIN RSA PRIVATE KEY-----") || pem.contains("-----BEGIN EC PRIVATE KEY-----")) {
            throw new IllegalArgumentException(KEY + ": " + file + " holds a PKCS#1 or SEC1 key; give its PKCS#8 form: "
                    + "openssl pkcs8 -topk8 -nocrypt -in " + file + " -out key.pem");
        }
        throw new IllegalArgumentException(KEY + ": " + file + " holds no PEM private key (-----BEGIN PRIVATE KEY-----"
                + " or -----BEGIN ENCRYPTED PRIVATE KEY-----)");
    }

    private static PKCS8EncodedKeySpec decrypt(VidocqConfig config, String file, byte[] der) {
        char[] password = value(config, KEY_PASSWORD).map(String::toCharArray).orElseThrow(
                () -> new IllegalArgumentException(KEY + ": " + file + " is encrypted: set " + KEY_PASSWORD));
        try {
            EncryptedPrivateKeyInfo info = new EncryptedPrivateKeyInfo(der);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(info.getAlgName());
            return info.getKeySpec(factory.generateSecret(new PBEKeySpec(password)));
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException(KEY + ": cannot decrypt " + file + " with " + KEY_PASSWORD
                    + " (wrong password, or an encryption the JDK does not support)", e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static PrivateKey decode(String file, PKCS8EncodedKeySpec spec) {
        for (String algorithm : KEY_ALGORITHMS) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (GeneralSecurityException _) {
                // the next algorithm
            }
        }
        throw new IllegalArgumentException(KEY + ": " + file + " holds a key that is none of " + KEY_ALGORITHMS);
    }

    /** The bytes of the first {@code -----BEGIN <type>-----} block of {@code pem}. */
    private static Optional<byte[]> pemBlock(String pem, String type) {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int start = pem.indexOf(begin);
        if (start < 0) {
            return Optional.empty();
        }
        int stop = pem.indexOf(end, start);
        if (stop < 0) {
            throw new IllegalArgumentException(KEY + ": a PEM block has no " + end);
        }
        try {
            return Optional.of(Base64.getMimeDecoder().decode(pem.substring(start + begin.length(), stop)));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(KEY + ": a PEM block is not Base64", e);
        }
    }

    /** The value of {@code key}, trimmed, empty when unset or blank. */
    private static Optional<String> value(VidocqConfig config, String key) {
        return config.getValue(key, String.class).map(String::trim).filter(v -> !v.isEmpty());
    }
}
