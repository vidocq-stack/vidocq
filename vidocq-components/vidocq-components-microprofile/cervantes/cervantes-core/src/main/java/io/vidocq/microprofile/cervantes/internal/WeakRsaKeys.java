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

import java.math.BigInteger;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Says when an RSA verification key is shorter than the recommended 2048 bits. Such a key is still accepted:
 * MicroProfile JWT 2.x requires RS256 with 1024-bit keys ("Supported Signature Algorithms"), and its TCK signs with
 * one. One {@code WARNING} per key, however often it is read again (a JWKS refresh), with its size and never its
 * material.
 */
final class WeakRsaKeys {

    /** The smallest RSA modulus, in bits, that is not warned. */
    static final int RECOMMENDED_BITS = 2048;

    private static final System.Logger LOG = System.getLogger(WeakRsaKeys.class.getName());

    /** The moduli already warned: public values, kept only to say each key once. */
    private static final Set<BigInteger> WARNED = ConcurrentHashMap.newKeySet();

    private WeakRsaKeys() {}

    /**
     * Warns once if {@code key} is an RSA key shorter than {@link #RECOMMENDED_BITS}.
     *
     * @param key the key just built
     * @param source where it was read, for the message ({@code "a PEM key"}, {@code "a JWK Set"})
     * @return {@code key}, unchanged
     */
    static PublicKey check(PublicKey key, String source) {
        if (key instanceof RSAPublicKey rsa) {
            int bits = rsa.getModulus().bitLength();
            if (bits < RECOMMENDED_BITS && WARNED.add(rsa.getModulus())) {
                LOG.log(System.Logger.Level.WARNING, "An RSA verification key of " + bits + " bits was read from "
                        + source + ". It is accepted, as MicroProfile JWT requires, but a key of "
                        + RECOMMENDED_BITS + " bits or more is recommended.");
            }
        }
        return key;
    }
}
