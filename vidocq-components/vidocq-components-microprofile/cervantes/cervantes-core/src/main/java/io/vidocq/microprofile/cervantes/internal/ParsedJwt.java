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

import jakarta.json.JsonObject;

import java.util.Arrays;
import java.util.Objects;

/**
 * Result of the decoding of a compact JWT, before signature verification.
 *
 * <p>Only the header is parsed: the payload stays the base64url segment it came as, and
 * {@link JwtParser#readClaims(ParsedJwt)} parses it once the signature has been checked.
 *
 * <p>The byte arrays take part in {@link #equals(Object)} and {@link #hashCode()} by content.
 * {@link #toString()} prints their lengths and never the raw token or its payload, parts of a bearer
 * credential that must not end up in a log.
 *
 * @param header header decoded JOSE ({@code alg}, {@code kid}, {@code typ},...)
 * @param payload the payload segment, base64url as received, neither decoded nor parsed
 * @param signingInput bytes {@code base64url(header).base64url(payload)} covered by the signature
 * @param signature decoded signature (base64url), raw form (JOSE {@code R‖S} for ECDSA)
 * @param rawToken     the original compact JWT
 */
// ArrayRecordComponent: the signature APIs take byte arrays, and equals, hashCode and toString below read them by
// content.
@SuppressWarnings("ArrayRecordComponent")
record ParsedJwt(JsonObject header, String payload, byte[] signingInput, byte[] signature, String rawToken) {

    @Override
    public boolean equals(Object other) {
        return other instanceof ParsedJwt(var otherHeader, var otherPayload, var otherSigningInput,
                                          var otherSignature, var otherRawToken)
                && header.equals(otherHeader)
                && Objects.equals(payload, otherPayload)
                && Arrays.equals(signingInput, otherSigningInput)
                && Arrays.equals(signature, otherSignature)
                && Objects.equals(rawToken, otherRawToken);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(header, payload, rawToken);
        result = 31 * result + Arrays.hashCode(signingInput);
        return 31 * result + Arrays.hashCode(signature);
    }

    @Override
    public String toString() {
        return "ParsedJwt[header=" + header + ", payload=" + payload.length() + " chars"
                + ", signingInput=" + signingInput.length + " bytes, signature=" + signature.length + " bytes]";
    }
}
