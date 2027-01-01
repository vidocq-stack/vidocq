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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.SecretKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The password of the key store that holds the key of an encrypted jar comes from the environment or from a file,
 * which a process listing does not show; the system property, which a command line does, is the last resort and is
 * warned about.
 */
class SjarKeyPasswordTest {

    private static final String ALIAS = "app";
    private static final String PASSWORD = "s3cr3t-Pa55";

    @TempDir
    Path tmp;

    private SecretKey key;
    private Path keystore;
    private final List<String> warnings = new ArrayList<>();

    @BeforeEach
    void keyStore() throws Exception {
        key = SjarKeyProvider.generateKey();
        keystore = tmp.resolve("keys.p12");
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setEntry(ALIAS, new KeyStore.SecretKeyEntry(key), new KeyStore.PasswordProtection(PASSWORD.toCharArray()));
        try (var out = Files.newOutputStream(keystore)) {
            store.store(out, PASSWORD.toCharArray());
        }
    }

    private SjarKeyProvider provider(Map<String, String> env, Map<String, String> properties) {
        Map<String, String> withStore = new java.util.HashMap<>(properties);
        withStore.put(SjarKeyProvider.PROP_KEYSTORE, keystore.toString());
        return new SjarKeyProvider(env::get, withStore::get, warnings::add);
    }

    @Test
    void the_password_can_come_from_the_environment_without_a_warning() {
        var provider = provider(Map.of(SjarKeyProvider.ENV_KEY_PASSWORD, PASSWORD), Map.of());

        assertArrayEquals(key.getEncoded(), provider.resolveKey(ALIAS).getEncoded());
        assertTrue(warnings.isEmpty(), warnings::toString);
    }

    @Test
    void the_password_can_come_from_a_file_named_by_the_environment_or_a_property() throws Exception {
        Path file = tmp.resolve("password");
        Files.writeString(file, PASSWORD + "\n");

        var byEnvironment = provider(Map.of(SjarKeyProvider.ENV_KEY_PASSWORD_FILE, file.toString()), Map.of());
        var byProperty = provider(Map.of(), Map.of(SjarKeyProvider.PROP_KEY_PASSWORD_FILE, file.toString()));

        assertArrayEquals(key.getEncoded(), byEnvironment.resolveKey(ALIAS).getEncoded());
        assertArrayEquals(key.getEncoded(), byProperty.resolveKey(ALIAS).getEncoded());
        assertTrue(warnings.isEmpty(), warnings::toString);
    }

    @Test
    void the_system_property_still_works_and_is_warned_about_without_quoting_the_password() {
        var provider = provider(Map.of(), Map.of(SjarKeyProvider.PROP_KEY_PASSWORD, PASSWORD));

        assertArrayEquals(key.getEncoded(), provider.resolveKey(ALIAS).getEncoded());
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains(SjarKeyProvider.ENV_KEY_PASSWORD), warnings.getFirst());
        assertFalse(warnings.getFirst().contains(PASSWORD), warnings.getFirst());
    }

    @Test
    void the_environment_wins_over_the_property_and_a_wrong_password_names_no_password() {
        var provider = provider(Map.of(SjarKeyProvider.ENV_KEY_PASSWORD, PASSWORD),
                Map.of(SjarKeyProvider.PROP_KEY_PASSWORD, "wrong"));
        assertArrayEquals(key.getEncoded(), provider.resolveKey(ALIAS).getEncoded());
        assertTrue(warnings.isEmpty(), warnings::toString);

        var wrong = provider(Map.of(SjarKeyProvider.ENV_KEY_PASSWORD, "not-" + PASSWORD), Map.of());
        SecurityException failure = assertThrows(SecurityException.class, () -> wrong.resolveKey(ALIAS));
        assertFalse(failure.getMessage().contains(PASSWORD), failure.getMessage());
    }

    @Test
    void an_unreadable_password_file_fails_naming_the_file_and_not_its_content() {
        var provider = provider(Map.of(SjarKeyProvider.ENV_KEY_PASSWORD_FILE, tmp.resolve("missing").toString()),
                Map.of());

        SecurityException failure = assertThrows(SecurityException.class, () -> provider.resolveKey(ALIAS));
        assertTrue(failure.getMessage().contains("missing"), failure.getMessage());
    }
}
