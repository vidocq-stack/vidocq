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

import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.spi.JsonProvider;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Decode a compact {@code header.payload.signature} JWT in {@link ParsedJwt}.
 *
 * <p>Decodes base64url (RFC 7515 §2, optional padding) and reads JSON via JSON-P (Champollion), in two steps:
 * {@link #parse(String)} reads the header only, which names the algorithm and the key, and keeps the payload
 * segment as it came; {@link #readClaims(ParsedJwt)} reads the payload, once {@link JwtSignatureVerifier} has
 * checked the signature over the raw segments. A token under a bad signature never reaches the JSON parser with
 * its payload. The checks of the claims are the role of {@link JwtClaimsValidator}.</p>
 */
final class JwtParser {

    private static final Base64.Decoder B64URL = Base64.getUrlDecoder();

    private final Supplier<JsonProvider> providerLookup;
    /** The JSON-P provider, looked up on the first token: {@code JsonProvider.provider()} runs a ServiceLoader each time. */
    private final AtomicReference<JsonProvider> provider = new AtomicReference<>();

    JwtParser() {
        this(JsonProvider::provider);
    }

    JwtParser(Supplier<JsonProvider> providerLookup) {
        this.providerLookup = providerLookup;
    }

    private JsonProvider provider() {
        JsonProvider found = provider.get();
        if (found == null) {
            provider.compareAndSet(null, providerLookup.get());
            found = provider.get();
        }
        return found;
    }

    ParsedJwt parse(String token) throws JwtValidationException {
        if (token == null || token.isBlank()) {
            throw new JwtValidationException("empty token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new JwtValidationException("a JWT must have exactly 3 dot-separated parts, got " + parts.length);
        }
        if (parts[2].isEmpty()) {
            throw new JwtValidationException("unsigned token (empty signature) is not accepted");
        }
        JsonObject header = readJson(parts[0], "header");
        byte[] signingInput = (parts[0] + '.' + parts[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] signature = decode(parts[2], "signature");
        return new ParsedJwt(header, parts[1], signingInput, signature, token);
    }

    /**
     * Reads the claims of a token whose signature has been checked: the payload segment is decoded and parsed only
     * here.
     */
    JsonObject readClaims(ParsedJwt jwt) throws JwtValidationException {
        return readJson(jwt.payload(), "payload");
    }

    private JsonObject readJson(String segment, String what) throws JwtValidationException {
        byte[] json = decode(segment, what);
        try (JsonReader reader = provider().createReader(new ByteArrayInputStream(json))) {
            return reader.readObject();
        } catch (RuntimeException e) {
            throw new JwtValidationException("invalid JSON in JWT " + what, e);
        }
    }

    private byte[] decode(String segment, String what) throws JwtValidationException {
        try {
            return B64URL.decode(segment);
        } catch (IllegalArgumentException e) {
            throw new JwtValidationException("invalid base64url in JWT " + what, e);
        }
    }
}
