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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Collectors;

import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import io.vidocq.transport.chappe.api.ClientAuth;

/**
 * The TLS settings of one listener, read from the keys of one prefix into an {@link SSLContext} with the JDK alone:
 * {@code tls.} for the {@value ListenerSettings#HTTPS} listener, {@code listener.<name>.tls.} for a
 * listener of {@code listeners}. The keys are the same after either prefix.
 *
 * <p>The server's key material is either a PEM certificate chain and its PKCS#8 key ({@value #CERT}, {@value #KEY},
 * and {@value #KEY_PASSWORD} for an encrypted key), or a key store ({@value #KEY_STORE},
 * {@value #KEY_STORE_PASSWORD}, {@value #KEY_STORE_TYPE}, and {@value #KEY_ALIAS} when it holds several key entries).
 * {@value #PROTOCOLS} and {@value #CIPHER_SUITES} narrow what a handshake negotiates.
 *
 * <p>A message of a failure names keys and files, never the value of a password. The passwords are read into
 * arrays wiped once used; the configuration itself still holds them as strings.
 *
 * @param settings the configuration
 * @param prefix the prefix of the keys, ending with a dot
 */
record TlsMaterial(ChappeSettings settings, String prefix) {

    private static final System.Logger LOG = System.getLogger(TlsMaterial.class.getName());

    private static final String AND = " and ";

    static final String CERT = "cert";
    static final String KEY = "key";
    static final String KEY_PASSWORD = "key-password";
    static final String KEY_STORE = "key-store";
    static final String KEY_STORE_PASSWORD = "key-store-password";
    static final String KEY_STORE_TYPE = "key-store-type";
    static final String KEY_ALIAS = "key-alias";
    static final String TRUST_CERT = "trust-cert";
    static final String TRUST_STORE = "trust-store";
    static final String TRUST_STORE_PASSWORD = "trust-store-password";
    static final String TRUST_STORE_TYPE = "trust-store-type";
    static final String CLIENT_AUTH = "client-auth";
    static final String PROTOCOLS = "protocols";
    static final String CIPHER_SUITES = "cipher-suites";

    /** The keys of a TLS prefix, without it. */
    static final List<String> KEYS = List.of(
            CERT,
            KEY,
            KEY_PASSWORD,
            KEY_STORE,
            KEY_STORE_PASSWORD,
            KEY_STORE_TYPE,
            KEY_ALIAS,
            TRUST_CERT,
            TRUST_STORE,
            TRUST_STORE_PASSWORD,
            TRUST_STORE_TYPE,
            CLIENT_AUTH,
            PROTOCOLS,
            CIPHER_SUITES);

    private static final String TLS13 = "TLSv1.3";
    /** The protocols a listener speaks when {@value #PROTOCOLS} is not set, those of them the JDK has not disabled. */
    private static final List<String> DEFAULT_PROTOCOLS = List.of(TLS13, "TLSv1.2");

    private static final String DEFAULT_STORE_TYPE = "PKCS12";
    private static final String ED_DSA = "EdDSA";
    /** The algorithms a PKCS#8 key may be of, tried in turn: PKCS#8 names it by an OID the JDK does not map back. */
    private static final List<String> KEY_ALGORITHMS = List.of("RSA", "EC", ED_DSA, "RSASSA-PSS");

    /**
     * What a listener needs to speak TLS.
     *
     * @param sslContext the server's key material, and the trust material that checks a client certificate; its
     *                   engines speak the protocols and offer the cipher suites of the configuration, no other
     * @param clientAuth whether a client is asked for a certificate
     */
    record Tls(SSLContext sslContext, ClientAuth clientAuth) {}

    /**
     * Reads the TLS settings of {@code prefix}.
     *
     * @return the settings, empty when the configuration gives no key material under the prefix
     * @throws IllegalArgumentException when a key is unknown or invalid, a file cannot be read or a password is wrong
     */
    static Optional<Tls> read(ChappeSettings settings, String prefix) {
        return new TlsMaterial(settings, prefix).read();
    }

    /**
     * The keys of {@code prefix} that are set, sorted: those a source lists under the prefix, and each of
     * {@code known} that a read finds. A source may list a key under a name of its own, as the environment lists
     * {@code VIDOCQ_CHAPPE_LISTENER_ADMIN_TLS_CERT}: only a read of the dotted key finds it, so the keys that decide
     * whether a setting is there are read, not looked for among the names (BUG-20261216-05).
     *
     * @param known the keys of the prefix, without it
     */
    static List<String> keysSet(ChappeSettings settings, String prefix, List<String> known) {
        TreeSet<String> set = new TreeSet<>(keysSet(settings, prefix));
        for (String key : known) {
            if (value(settings, prefix + key).isPresent()) {
                set.add(prefix + key);
            }
        }
        return List.copyOf(set);
    }

    /**
     * The keys of {@code prefix} that a source lists and that are set, sorted: what checks for unknown keys, which
     * cannot be read by name. A key of the environment is not among them; {@link #keysSet(ChappeSettings, String, List)}
     * finds the known ones.
     */
    static List<String> keysSet(ChappeSettings settings, String prefix) {
        List<String> set = new ArrayList<>();
        for (String name : settings.keys()) {
            if (name.startsWith(prefix) && value(settings, name).isPresent()) {
                set.add(name);
            }
        }
        Collections.sort(set);
        return set;
    }

    /**
     * What a context of {@link #read} speaks, for the startup report: its protocols, its cipher suites, the key entry
     * it serves when the configuration names one, the client certificate it asks for.
     */
    static String describe(SSLContext context) {
        return context instanceof ListenerSslContext listener ? listener.description() : context.getProtocol();
    }

    /** How to give the key material of this prefix, for the message of a key that needs it. */
    String keyMaterialHint() {
        return "set " + name(CERT) + AND + name(KEY) + ", or " + name(KEY_STORE);
    }

    /**
     * Fails on a key of {@code prefix} that is set and is none of {@code known}: it would do nothing, without a word
     * (BUG-20261205-13). An entry of {@code known} that ends with {@code .*} stands for every key below it.
     */
    static void checkKeys(ChappeSettings settings, String prefix, List<String> known) {
        for (String name : keysSet(settings, prefix)) {
            String key = name.substring(prefix.length());
            if (known.stream()
                    .noneMatch(
                            k -> k.endsWith(".*") ? key.startsWith(k.substring(0, k.length() - 1)) : k.equals(key))) {
                throw new IllegalArgumentException(settings.name(name) + " is not a key of "
                        + settings.name(prefix) + "*: "
                        + known.stream().map(k -> settings.name(prefix + k)).collect(Collectors.joining(", ")));
            }
        }
    }

    private Optional<Tls> read() {
        checkKeys(settings, prefix, KEYS);
        Optional<String> cert = value(CERT);
        Optional<String> key = value(KEY);
        Optional<String> keyStore = value(KEY_STORE);
        if (cert.isEmpty() && key.isEmpty() && keyStore.isEmpty()) {
            return Optional.empty();
        }
        if (keyStore.isPresent() && (cert.isPresent() || key.isPresent())) {
            throw new IllegalArgumentException(
                    "set either " + name(CERT) + AND + name(KEY) + ", or " + name(KEY_STORE) + ", not both");
        }
        if (keyStore.isEmpty() && (cert.isEmpty() || key.isEmpty())) {
            throw new IllegalArgumentException(name(CERT) + AND + name(KEY) + " go together: set both, the PEM"
                    + " certificate chain and its private key");
        }
        Optional<String> alias = value(KEY_ALIAS);
        if (alias.isPresent() && keyStore.isEmpty()) {
            throw new IllegalArgumentException(
                    name(KEY_ALIAS) + " names a key entry of " + name(KEY_STORE) + ": PEM files hold one key");
        }
        KeyManagerFactory keys = keyStore.isPresent()
                ? storeKeyManagers(storeFromKeys(KEY_STORE, KEY_STORE_PASSWORD, KEY_STORE_TYPE), alias)
                : pemKeyManagers(cert.orElseThrow(), key.orElseThrow());
        ClientAuth clientAuth = clientAuth();
        SSLContext context = context(keys, clientAuth);
        String[] protocols = protocols(context);
        String[] cipherSuites = cipherSuites(context, protocols);
        StringBuilder description = new StringBuilder(String.join(", ", protocols))
                .append(", ")
                .append(cipherSuites.length == 0 ? "the JDK's cipher suites" : String.join(", ", cipherSuites));
        alias.ifPresent(
                entry -> description.append(", key entry '").append(entry).append('\''));
        if (clientAuth != ClientAuth.NONE) {
            description
                    .append(", client certificate ")
                    .append(value(CLIENT_AUTH).orElseThrow().toLowerCase(Locale.ROOT));
        }
        return Optional.of(
                new Tls(new ListenerSslContext(context, protocols, cipherSuites, description.toString()), clientAuth));
    }

    /** The context of the JDK, initialised with the server's keys and the trust material of the configuration. */
    private SSLContext context(KeyManagerFactory keys, ClientAuth clientAuth) {
        Optional<TrustManager[]> trust = trustManagers();
        if (clientAuth != ClientAuth.NONE && trust.isEmpty()) {
            // A null trust manager array falls back to the JDK's cacerts: any certificate a public CA issued would
            // pass.
            throw new IllegalArgumentException(name(CLIENT_AUTH) + "="
                    + value(CLIENT_AUTH).orElseThrow()
                    + " needs the certificates a client may present, or their CA: set " + name(TRUST_STORE) + " or "
                    + name(TRUST_CERT));
        }
        if (clientAuth == ClientAuth.NONE && trust.isPresent()) {
            // Accepted, as it always was: the trust material is read and unused, and no client certificate is asked
            // for, which an operator who set it may not expect (BUG-20261221-43).
            String trustKeys = trustKeysSet();
            LOG.log(
                    System.Logger.Level.WARNING,
                    trustKeys + " set while " + name(CLIENT_AUTH)
                            + " is none: no client certificate is asked for, and the trust material is not used. Set "
                            + name(CLIENT_AUTH) + " to request or required, or remove " + trustKeys);
        }
        try {
            // Never the "TLS" alias: the protocols an engine speaks are set from the configuration.
            SSLContext context = SSLContext.getInstance(TLS13);
            // No trust material: no client certificate is asked for, and the JDK's default is never consulted.
            context.init(keys.getKeyManagers(), trust.orElse(null), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "cannot build the TLS context of " + settings.name(prefix) + "*: " + e.getMessage(), e);
        }
    }

    /** The keys of the trust material that are set, as the settings write them: {@code tls.trust-cert and tls.trust-store}. */
    private String trustKeysSet() {
        List<String> set = new ArrayList<>(2);
        if (value(TRUST_CERT).isPresent()) {
            set.add(name(TRUST_CERT));
        }
        if (value(TRUST_STORE).isPresent()) {
            set.add(name(TRUST_STORE));
        }
        return String.join(AND, set);
    }

    /**
     * The protocols of {@value #PROTOCOLS}, TLS 1.3 and 1.2 when it is not set: each one known to the JDK and not
     * disabled by its security properties.
     */
    private String[] protocols(SSLContext context) {
        List<String> enabled = List.of(serverEngine(context).getEnabledProtocols());
        Optional<String> raw = value(PROTOCOLS);
        if (raw.isEmpty()) {
            List<String> defaults =
                    DEFAULT_PROTOCOLS.stream().filter(enabled::contains).toList();
            if (defaults.isEmpty()) {
                throw new IllegalArgumentException(
                        "the JDK's security properties disable " + String.join(AND, DEFAULT_PROTOCOLS)
                                + ": no protocol is left for " + settings.name(prefix) + "*");
            }
            return defaults.toArray(String[]::new);
        }
        List<String> asked = list(PROTOCOLS, raw.get());
        List<String> supported = List.of(context.getSupportedSSLParameters().getProtocols());
        for (String protocol : asked) {
            if (!supported.contains(protocol)) {
                throw new IllegalArgumentException(name(PROTOCOLS) + ": unknown protocol '" + protocol
                        + "', the JDK speaks " + String.join(", ", enabled));
            }
            if (!enabled.contains(protocol)) {
                throw new IllegalArgumentException(name(PROTOCOLS) + ": '" + protocol + "' is disabled by the JDK's"
                        + " security properties (jdk.tls.disabledAlgorithms), which leave "
                        + String.join(", ", enabled));
            }
        }
        return asked.toArray(String[]::new);
    }

    /**
     * The cipher suites of {@value #CIPHER_SUITES}, in its order, none when it is not set, for those of the JDK: each
     * one known to the JDK and not disabled by its security properties, and one at least of a protocol the listener
     * speaks.
     */
    private String[] cipherSuites(SSLContext context, String[] protocols) {
        Optional<String> raw = value(CIPHER_SUITES);
        if (raw.isEmpty()) {
            return new String[0];
        }
        List<String> asked = list(CIPHER_SUITES, raw.get());
        List<String> supported = List.of(context.getSupportedSSLParameters().getCipherSuites());
        for (String suite : asked) {
            if (!supported.contains(suite)) {
                throw new IllegalArgumentException(name(CIPHER_SUITES) + ": "
                        + (knownToTheJdk(context, suite)
                                ? "'" + suite
                                        + "' is disabled by the JDK's security properties (jdk.tls.disabledAlgorithms)"
                                : "unknown cipher suite '" + suite + "'")
                        + "; the JDK offers " + String.join(", ", supported));
            }
        }
        // A suite of TLS 1.3 names no key exchange (TLS_AES_128_GCM_SHA256); one of an older version has _WITH_.
        boolean tls13 = List.of(protocols).contains(TLS13) && asked.stream().anyMatch(s -> !s.contains("_WITH_"));
        boolean older =
                !List.of(protocols).equals(List.of(TLS13)) && asked.stream().anyMatch(s -> s.contains("_WITH_"));
        if (!tls13 && !older) {
            throw new IllegalArgumentException(
                    name(CIPHER_SUITES) + " lists no cipher suite of " + String.join(" or ", protocols)
                            + ", the protocols of " + name(PROTOCOLS) + ": no handshake would succeed");
        }
        return asked.toArray(String[]::new);
    }

    /** Whether the JDK knows the name of a cipher suite it does not offer: it then disabled it. */
    private static boolean knownToTheJdk(SSLContext context, String suite) {
        try {
            serverEngine(context).setEnabledCipherSuites(new String[] {suite});
            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static SSLEngine serverEngine(SSLContext context) {
        SSLEngine engine = context.createSSLEngine();
        engine.setUseClientMode(false);
        return engine;
    }

    /** The entries of a comma-separated value, trimmed, one at least. */
    private List<String> list(String key, String raw) {
        List<String> entries = Arrays.stream(raw.split(",", -1))
                .map(String::trim)
                .filter(e -> !e.isEmpty())
                .distinct()
                .toList();
        if (entries.isEmpty()) {
            throw new IllegalArgumentException(name(key) + " lists nothing: '" + raw + "'");
        }
        return entries;
    }

    private ClientAuth clientAuth() {
        Optional<String> raw = value(CLIENT_AUTH);
        return switch (raw.orElse("none").toLowerCase(Locale.ROOT)) {
            case "none" -> ClientAuth.NONE;
            case "request" -> ClientAuth.WANT;
            case "required" -> ClientAuth.NEED;
            default ->
                throw new IllegalArgumentException(
                        name(CLIENT_AUTH) + " is one of none, request, required," + " got '" + raw.orElseThrow() + "'");
        };
    }

    /** The key managers of a PEM certificate chain and its PKCS#8 key. */
    private KeyManagerFactory pemKeyManagers(String cert, String key) {
        List<Certificate> chain = certificates(name(CERT), cert);
        if (chain.isEmpty()) {
            throw new IllegalArgumentException(name(CERT) + ": " + cert + " holds no certificate");
        }
        PrivateKey privateKey = privateKey(key);
        String mismatch = name(KEY) + ": the key of " + key + " does not go with the certificate of " + cert;
        try {
            if (!goTogether(privateKey, chain.getFirst().getPublicKey())) {
                throw new IllegalArgumentException(mismatch + ", " + name(CERT) + ", whose first certificate is the"
                        + " server's: no handshake would succeed");
            }
            return keyManagers(privateKey, chain.toArray(Certificate[]::new));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(mismatch + ": " + e.getMessage(), e);
        }
    }

    /**
     * The key managers of one key entry of a key store: the one {@value #KEY_ALIAS} names, or the only one. The JDK's
     * key manager would otherwise choose among several entries by itself, at each handshake.
     */
    private KeyManagerFactory storeKeyManagers(Store store, Optional<String> alias) {
        String entry = keyEntry(store, alias);
        char[] password = value(KEY_STORE_PASSWORD).map(String::toCharArray).orElseThrow();
        try {
            PrivateKey key = (PrivateKey) store.keyStore().getKey(entry, password);
            Certificate[] chain = store.keyStore().getCertificateChain(entry);
            if (!goTogether(key, chain[0].getPublicKey())) {
                throw new IllegalArgumentException(name(KEY_STORE) + ": the private key '" + entry + "' of "
                        + store.file() + " does not go with its certificate: no handshake would succeed");
            }
            return keyManagers(key, chain);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    name(KEY_STORE) + ": cannot read the private key '" + entry + "' of "
                            + store.file() + " with " + name(KEY_STORE_PASSWORD)
                            + " (a key protected by another password is not supported)",
                    e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** The alias of the key entry to serve: the one asked for, which must exist, or the only one of the store. */
    private String keyEntry(Store store, Optional<String> alias) {
        List<String> entries = new ArrayList<>();
        try {
            for (String candidate : Collections.list(store.keyStore().aliases())) {
                if (store.keyStore().entryInstanceOf(candidate, KeyStore.PrivateKeyEntry.class)) {
                    entries.add(candidate);
                }
            }
            Collections.sort(entries);
            if (alias.isPresent()) {
                if (!store.keyStore().entryInstanceOf(alias.get(), KeyStore.PrivateKeyEntry.class)) {
                    throw new IllegalArgumentException(
                            name(KEY_ALIAS) + ": no key entry '" + alias.get() + "' in " + store.file()
                                    + ", which holds " + (entries.isEmpty() ? "none" : String.join(", ", entries)));
                }
                return alias.get();
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    name(KEY_STORE) + ": cannot list the entries of " + store.file() + ": " + e.getMessage(), e);
        }
        if (entries.isEmpty()) {
            throw new IllegalArgumentException(name(KEY_STORE) + ": " + store.file() + " holds no key entry, only"
                    + " certificates: the server needs its private key");
        }
        if (entries.size() > 1) {
            throw new IllegalArgumentException(name(KEY_STORE) + ": " + store.file() + " holds several key entries, "
                    + String.join(", ", entries) + ": set " + name(KEY_ALIAS) + " to the one the listener serves");
        }
        return entries.getFirst();
    }

    /**
     * Whether {@code key} is the private half of {@code certified}. The JDK does not check it: a context built with two
     * halves that differ starts, and fails each handshake (BUG-20261205-12). A key of an algorithm not known here is
     * left to the JDK.
     */
    private static boolean goTogether(PrivateKey key, PublicKey certified) throws GeneralSecurityException {
        if (key instanceof RSAKey secret && certified instanceof RSAKey open) {
            return secret.getModulus().equals(open.getModulus());
        }
        if (!key.getAlgorithm().equals(certified.getAlgorithm())) {
            return false;
        }
        return switch (key.getAlgorithm()) {
            case "EC" -> signs(key, certified, "SHA256withECDSA");
            case ED_DSA -> signs(key, certified, ED_DSA);
            default -> true;
        };
    }

    /** Whether {@code certified} verifies what {@code key} signs. */
    private static boolean signs(PrivateKey key, PublicKey certified, String algorithm)
            throws GeneralSecurityException {
        byte[] probe = "chappe".getBytes(StandardCharsets.US_ASCII);
        Signature signer = Signature.getInstance(algorithm);
        signer.initSign(key);
        signer.update(probe);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance(algorithm);
        verifier.initVerify(certified);
        verifier.update(probe);
        try {
            return verifier.verify(signature);
        } catch (SignatureException _) {
            return false; // a signature of another curve has another size
        }
    }

    /** The key managers of one private key and its certificate chain, through an in-memory key store. */
    private static KeyManagerFactory keyManagers(PrivateKey key, Certificate[] chain) throws GeneralSecurityException {
        char[] protection = new char[0];
        KeyStore store = emptyStore();
        store.setKeyEntry("chappe", key, protection, chain);
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, protection);
        return factory;
    }

    /** The trust managers that check a client certificate, empty when the configuration gives none. */
    private Optional<TrustManager[]> trustManagers() {
        Optional<String> trustStore = value(TRUST_STORE);
        Optional<String> trustCert = value(TRUST_CERT);
        if (trustStore.isEmpty() && trustCert.isEmpty()) {
            if (value(TRUST_STORE_PASSWORD).isPresent()
                    || value(TRUST_STORE_TYPE).isPresent()) {
                throw new IllegalArgumentException(
                        name(TRUST_STORE_PASSWORD) + AND + name(TRUST_STORE_TYPE) + " need " + name(TRUST_STORE));
            }
            return Optional.empty();
        }
        KeyStore trusted = trustStore.isPresent()
                ? storeFromKeys(TRUST_STORE, TRUST_STORE_PASSWORD, TRUST_STORE_TYPE)
                        .keyStore()
                : emptyStore();
        trustCert.ifPresent(files -> trust(trusted, files));
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trusted);
            return Optional.of(factory.getTrustManagers());
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "cannot read the trust material of " + name(TRUST_STORE) + "/" + name(TRUST_CERT) + ": "
                            + e.getMessage(),
                    e);
        }
    }

    /** Adds to {@code trusted} the certificates of {@code files}, comma-separated. */
    private void trust(KeyStore trusted, String files) {
        int i = 0;
        for (String raw : files.split(",", -1)) {
            String file = raw.trim();
            if (file.isEmpty()) continue;
            for (Certificate c : certificates(name(TRUST_CERT), file)) {
                try {
                    trusted.setCertificateEntry("chappe-trusted-" + i++, c);
                } catch (GeneralSecurityException e) {
                    throw new IllegalArgumentException(
                            name(TRUST_CERT) + ": cannot trust a certificate of " + file + ": " + e.getMessage(), e);
                }
            }
        }
    }

    private record Store(String file, KeyStore keyStore) {}

    /** The key store a file key, its password key and its type key name. */
    private Store storeFromKeys(String fileKey, String passwordKey, String typeKey) {
        String file = value(fileKey).orElseThrow();
        String type = value(typeKey).orElse(DEFAULT_STORE_TYPE);
        char[] password = value(passwordKey)
                .map(String::toCharArray)
                .orElseThrow(() ->
                        new IllegalArgumentException(name(fileKey) + " needs its password: set " + name(passwordKey)));
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            KeyStore store = KeyStore.getInstance(type);
            store.load(in, password);
            return new Store(file, store);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(name(fileKey) + ": no file " + file);
        } catch (java.security.KeyStoreException e) {
            throw new IllegalArgumentException(name(typeKey) + ": unknown key store type '" + type + "'", e);
        } catch (IOException | GeneralSecurityException e) {
            // A wrong password and a damaged file both land here; the JDK's message names neither the password.
            throw new IllegalArgumentException(
                    name(fileKey) + ": cannot read " + file + " as a " + type + " key store with " + name(passwordKey)
                            + " (wrong password, wrong type or damaged file)",
                    e);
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

    /** The X.509 certificates of a PEM (or DER) file, in file order; {@code key} is the full name of its key. */
    private static List<Certificate> certificates(String key, String file) {
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            Collection<? extends Certificate> read =
                    CertificateFactory.getInstance("X.509").generateCertificates(in);
            return List.copyOf(read);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(key + ": no file " + file);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    key + ": cannot read the certificates of " + file + ": " + e.getMessage(), e);
        }
    }

    /** The PKCS#8 private key of a PEM file, decrypted with {@value #KEY_PASSWORD} when it is encrypted. */
    private PrivateKey privateKey(String file) {
        String pem;
        try {
            pem = Files.readString(Path.of(file), StandardCharsets.US_ASCII);
        } catch (NoSuchFileException _) {
            throw new IllegalArgumentException(name(KEY) + ": no file " + file);
        } catch (IOException e) {
            throw new IllegalArgumentException(name(KEY) + ": cannot read " + file + ": " + e.getMessage(), e);
        }
        Optional<byte[]> plain = pemBlock(pem, "PRIVATE KEY");
        if (plain.isPresent()) {
            return decode(file, new PKCS8EncodedKeySpec(plain.get()));
        }
        Optional<byte[]> encrypted = pemBlock(pem, "ENCRYPTED PRIVATE KEY");
        if (encrypted.isPresent()) {
            return decode(file, decrypt(file, encrypted.get()));
        }
        if (pem.contains("-----BEGIN RSA PRIVATE KEY-----") || pem.contains("-----BEGIN EC PRIVATE KEY-----")) {
            throw new IllegalArgumentException(name(KEY) + ": " + file + " holds a PKCS#1 or SEC1 key; give its PKCS#8"
                    + " form: openssl pkcs8 -topk8 -nocrypt -in " + file + " -out key.pem");
        }
        throw new IllegalArgumentException(name(KEY) + ": " + file + " holds no PEM private key (-----BEGIN PRIVATE"
                + " KEY----- or -----BEGIN ENCRYPTED PRIVATE KEY-----)");
    }

    private PKCS8EncodedKeySpec decrypt(String file, byte[] der) {
        char[] password = value(KEY_PASSWORD)
                .map(String::toCharArray)
                .orElseThrow(() -> new IllegalArgumentException(
                        name(KEY) + ": " + file + " is encrypted: set " + name(KEY_PASSWORD)));
        try {
            EncryptedPrivateKeyInfo info = new EncryptedPrivateKeyInfo(der);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(info.getAlgName());
            return info.getKeySpec(factory.generateSecret(new PBEKeySpec(password)));
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    name(KEY) + ": cannot decrypt " + file + " with " + name(KEY_PASSWORD)
                            + " (wrong password, or an encryption the JDK does not support)",
                    e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private PrivateKey decode(String file, PKCS8EncodedKeySpec spec) {
        for (String algorithm : KEY_ALGORITHMS) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (GeneralSecurityException _) {
                // the next algorithm
            }
        }
        throw new IllegalArgumentException(name(KEY) + ": " + file + " holds a key that is none of " + KEY_ALGORITHMS);
    }

    /** The bytes of the first {@code -----BEGIN <type>-----} block of {@code pem}. */
    private Optional<byte[]> pemBlock(String pem, String type) {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int start = pem.indexOf(begin);
        if (start < 0) {
            return Optional.empty();
        }
        int stop = pem.indexOf(end, start);
        if (stop < 0) {
            throw new IllegalArgumentException(name(KEY) + ": a PEM block has no " + end);
        }
        try {
            return Optional.of(Base64.getMimeDecoder().decode(pem.substring(start + begin.length(), stop)));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name(KEY) + ": a PEM block is not Base64", e);
        }
    }

    /** The full name of a key of this prefix. */
    private String name(String key) {
        return settings.name(prefix + key);
    }

    /** The value of a key of this prefix, trimmed, empty when unset or blank. */
    private Optional<String> value(String key) {
        return value(settings, prefix + key);
    }

    /** {@code keys} as a message names them, comma-separated. */
    static String named(ChappeSettings settings, List<String> keys) {
        return keys.stream().map(settings::name).collect(Collectors.joining(", "));
    }

    /** The value of {@code name}, trimmed, empty when unset or blank. */
    static Optional<String> value(ChappeSettings settings, String name) {
        return settings.value(name).map(String::trim).filter(v -> !v.isEmpty());
    }
}
