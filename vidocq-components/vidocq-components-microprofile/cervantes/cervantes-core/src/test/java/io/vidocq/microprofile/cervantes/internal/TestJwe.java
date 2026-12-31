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
package io.vidocq.microprofile.cervantes.internal;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Forge a compact JWE ({@code RSA-OAEP-256} + {@code A256GCM}) wrapping a JWS — transmitter side,
 * Inverse of {@link JweDecryptor}, for testing. {@code javax.crypto} only.
 */
final class TestJwe {

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();

    private TestJwe() {}

    /** Encrypts {@code nestedJws} for recipient {@code recipientPublic} (RSA-OAEP-256 / A256GCM). */
    static String encrypt(String nestedJws, PublicKey recipientPublic) throws Exception {
        return encrypt(nestedJws, recipientPublic,
                "{\"alg\":\"RSA-OAEP-256\",\"enc\":\"A256GCM\",\"cty\":\"JWT\"}", true);
    }

    /**
     * Encrypts {@code nestedJws} with an arbitrary protected header; the content key is wrapped with
     * RSA-OAEP-256 when {@code oaepSha256}, RSA-OAEP (SHA-1) otherwise, and the content is always
     * AES-256-GCM (whatever the header claims, so that header checks can be exercised).
     */
    static String encrypt(String nestedJws, PublicKey recipientPublic, String protectedHeader, boolean oaepSha256)
            throws Exception {
        return encrypt(nestedJws, recipientPublic, protectedHeader, oaepSha256, 32, 12);
    }

    /** As above, with a content key and an initialization vector of the given lengths, in bytes. */
    static String encrypt(String nestedJws, PublicKey recipientPublic, String protectedHeader, boolean oaepSha256,
                          int contentKeyLength, int ivLength) throws Exception {
        String b64Header = B64URL.encodeToString(protectedHeader.getBytes(StandardCharsets.US_ASCII));

        byte[] cek = new byte[contentKeyLength];
        RANDOM.nextBytes(cek);

        // AES-GCM content, AAD = ASCII(base64url(header))
        byte[] iv = new byte[ivLength];
        RANDOM.nextBytes(iv);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, iv));
        aes.updateAAD(b64Header.getBytes(StandardCharsets.US_ASCII));
        byte[] cipherAndTag = aes.doFinal(nestedJws.getBytes(StandardCharsets.UTF_8));

        int tagLen = 16; // 128 bits
        byte[] ciphertext = Arrays.copyOfRange(cipherAndTag, 0, cipherAndTag.length - tagLen);
        byte[] tag = Arrays.copyOfRange(cipherAndTag, cipherAndTag.length - tagLen, cipherAndTag.length);

        return String.join(".",
                b64Header,
                wrap(cek, recipientPublic, oaepSha256),
                B64URL.encodeToString(iv),
                B64URL.encodeToString(ciphertext),
                B64URL.encodeToString(tag));
    }

    /** The second part of a JWE: the content key, encrypted for the recipient. Anyone can write it. */
    static String wrap(byte[] contentKey, PublicKey recipientPublic, boolean oaepSha256) throws Exception {
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE, recipientPublic, oaepSha256
                ? new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
                : new OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT));
        return B64URL.encodeToString(rsa.doFinal(contentKey));
    }
}
