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

import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonWriter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

/**
 * Test tools: generation of key pairs and JWT forge signed, without any JWT library
 * third party (java.security + JSON-P Champollion). Re-used by validation tests.
 *
 * <p>For ECDSA, {@code Signature.sign()} produces DER; transcoded to JOSE {@code R‖S}
 * via {@link EcdsaSignatures#derToJose} to produce a JWS compliant RFC 7518 §3.4.</p>
 */
final class TestJwts {

    static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private TestJwts() {}

    static KeyPair rsaKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    static KeyPair ecKeyPair(String curve) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec(curve)); // e.g. "secp256r1" for ES256
        return g.generateKeyPair();
    }

    /** Forges a signed compact JWT. */
    static String sign(JsonObject header, JsonObject claims, PrivateKey key, SignatureAlgorithm alg) throws Exception {
        return signSegments(B64URL.encodeToString(toJsonBytes(header)), B64URL.encodeToString(toJsonBytes(claims)),
                key, alg);
    }

    /** Signs the two given segments as they are, even when the payload segment is no base64url or no JSON. */
    static String signSegments(String h, String p, PrivateKey key, SignatureAlgorithm alg) throws Exception {
        byte[] signingInput = (h + '.' + p).getBytes(StandardCharsets.US_ASCII);

        Signature signer = Signature.getInstance(alg.jcaName());
        signer.initSign(key);
        signer.update(signingInput);
        byte[] raw = signer.sign();
        byte[] jose = alg.family() == SignatureAlgorithm.Family.EC
                ? EcdsaSignatures.derToJose(raw, alg.ecCoordinateOctets())
                : raw;
        return h + '.' + p + '.' + B64URL.encodeToString(jose);
    }

    /** Minimal JOSE header {@code {"alg":..., "typ":"JWT"}} (+ optional kid). */
    static JsonObject header(SignatureAlgorithm alg, String kid) {
        var b = Json.createObjectBuilder().add("alg", alg.name()).add("typ", "JWT");
        if (kid != null) b.add("kid", kid);
        return b.build();
    }

    private static byte[] toJsonBytes(JsonObject o) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JsonWriter w = Json.createWriter(out)) {
            w.writeObject(o);
        }
        return out.toByteArray();
    }
}
