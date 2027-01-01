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
package io.vidocq.jakartaee.vauban.sjar;

import io.vidocq.jakartaee.vauban.classloader.spi.PluginContext;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Resolves encryption keys from multiple sources:
 * <ol>
 *   <li>Environment variable: {@code VAUBAN_SJAR_KEY} (hex-encoded 256-bit key)</li>
 *   <li>Java Keystore: {@code -Dvauban.sjar.keystore}, and its password from the environment variable
 *       {@code VAUBAN_SJAR_KEYPASSWORD}, else from the file that {@code VAUBAN_SJAR_KEYPASSWORD_FILE} or
 *       {@code -Dvauban.sjar.keypasswordfile} names, else (warned about) from {@code -Dvauban.sjar.keypassword}, which
 *       a process listing shows</li>
 *   <li>Programmatic callback via custom {@link PluginContext}</li>
 * </ol>
 */
public final class SjarKeyProvider implements PluginContext {

    public static final String ENV_KEY = "VAUBAN_SJAR_KEY";
    public static final String PROP_KEYSTORE = "vauban.sjar.keystore";
    public static final String PROP_KEY_PASSWORD = "vauban.sjar.keypassword";
    /** Environment variable holding the password of the key store. */
    public static final String ENV_KEY_PASSWORD = "VAUBAN_SJAR_KEYPASSWORD";
    /** Environment variable naming a file that holds the password of the key store. */
    public static final String ENV_KEY_PASSWORD_FILE = "VAUBAN_SJAR_KEYPASSWORD_FILE";
    /** System property naming a file that holds the password of the key store. */
    public static final String PROP_KEY_PASSWORD_FILE = "vauban.sjar.keypasswordfile";

    private static final System.Logger LOG = System.getLogger(SjarKeyProvider.class.getName());

    private final UnaryOperator<String> environment;
    private final UnaryOperator<String> properties;
    private final Consumer<String> warn;

    /** The provider of the process: its environment and its system properties. */
    public SjarKeyProvider() {
        this(System::getenv, System::getProperty, message -> LOG.log(System.Logger.Level.WARNING, message));
    }

    SjarKeyProvider(UnaryOperator<String> environment, UnaryOperator<String> properties,
                    Consumer<String> warn) {
        this.environment = environment;
        this.properties = properties;
        this.warn = warn;
    }

    @Override
    public SecretKey resolveKey(String keyAlias) {
        // 1. Try environment variable
        var envKey = environment.apply(ENV_KEY);
        if (envKey != null && !envKey.isBlank()) {
            return fromHex(envKey);
        }

        // 2. Try Java Keystore
        var keystorePath = properties.apply(PROP_KEYSTORE);
        if (keystorePath != null) {
            return fromKeystore(keystorePath, keyAlias);
        }

        throw new SecurityException(
                "No SJAR key found. Set " + ENV_KEY + " env var or " + PROP_KEYSTORE + " system property.");
    }

    @Override
    public Optional<String> property(String name) {
        var sysProp = properties.apply("vauban.sjar." + name);
        if (sysProp != null) return Optional.of(sysProp);
        return Optional.empty();
    }

    private static SecretKey fromHex(String hex) {
        var bytes = HexFormat.of().parseHex(hex.strip());
        if (bytes.length != 32) {
            throw new SecurityException(
                    ENV_KEY + " must be 64 hex characters (256-bit key), got " + hex.length() + " chars");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    /**
     * The password of the key store: the environment variable, then the file, then the system property, which a
     * process listing, a crash log or a service unit shows and which is therefore warned about (the password is not
     * quoted). Empty when none is set.
     */
    private char[] keyStorePassword() {
        var fromEnvironment = environment.apply(ENV_KEY_PASSWORD);
        if (fromEnvironment != null) {
            return fromEnvironment.toCharArray();
        }
        var file = environment.apply(ENV_KEY_PASSWORD_FILE);
        if (file == null || file.isBlank()) {
            file = properties.apply(PROP_KEY_PASSWORD_FILE);
        }
        if (file != null && !file.isBlank()) {
            try {
                return Files.readString(Path.of(file)).strip().toCharArray();
            } catch (IOException | RuntimeException e) {
                throw new SecurityException("Cannot read the key store password file " + file, e);
            }
        }
        var fromProperty = properties.apply(PROP_KEY_PASSWORD);
        if (fromProperty != null) {
            warn.accept("Vauban: the key store password of the encrypted jars is read from the system property "
                    + PROP_KEY_PASSWORD + ", which a process listing shows: set the environment variable "
                    + ENV_KEY_PASSWORD + " or name a file in " + ENV_KEY_PASSWORD_FILE + " instead");
            return fromProperty.toCharArray();
        }
        return new char[0];
    }

    @SuppressWarnings("java:S112") // Wrapping security exceptions
    private SecretKey fromKeystore(String path, String alias) {
        try {
            var password = keyStorePassword();
            var ks = KeyStore.getInstance("PKCS12");
            try (var is = Files.newInputStream(Path.of(path))) {
                ks.load(is, password);
            }
            var entry = ks.getEntry(alias, new KeyStore.PasswordProtection(password));
            if (entry instanceof KeyStore.SecretKeyEntry ske) {
                return ske.getSecretKey();
            }
            throw new SecurityException("Keystore entry '" + alias + "' is not a secret key");
        } catch (GeneralSecurityException | IOException e) {
            throw new SecurityException("Failed to load key '" + alias + "' from " + path, e);
        }
    }

    /**
     * Create a simple PluginContext with a fixed key (for testing or programmatic use).
     */
    public static PluginContext withKey(SecretKey key) {
        return new PluginContext() {
            @Override
            public SecretKey resolveKey(String keyAlias) {
                return key;
            }

            @Override
            public Optional<String> property(String name) {
                return Optional.empty();
            }
        };
    }

    /**
     * Generate a new random AES-256 key for SJAR encryption.
     */
    public static SecretKey generateKey() {
        try {
            var keyGen = javax.crypto.KeyGenerator.getInstance("AES");
            keyGen.init(256);
            return keyGen.generateKey();
        } catch (GeneralSecurityException e) {
            throw new SecurityException("Failed to generate AES-256 key", e);
        }
    }
}
