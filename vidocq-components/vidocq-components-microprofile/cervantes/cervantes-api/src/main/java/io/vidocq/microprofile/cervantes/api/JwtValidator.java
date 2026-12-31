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
package io.vidocq.microprofile.cervantes.api;

import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Validates a compact JWT ({@code header.payload.signature}) and produces a {@link JsonWebToken} from it.
 *
 * <p>Validation chains parsing, key resolution ({@link KeyResolver}), signature
 * verification, then claim validation according to a {@link JwtConfig}. Any failure raises a
 * {@link JwtValidationException} — a valid token never yields {@code null}.</p>
 */
public interface JwtValidator {

    /**
     * @param token compact JWT (without {@code "Bearer "} prefix)
     * @return the {@link JsonWebToken} principal if the token is valid
     * @throws JwtValidationException if the token is malformed, not correctly signed, or invalid
     */
    JsonWebToken validate(String token) throws JwtValidationException;
}
