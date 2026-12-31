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
package io.vidocq.microprofile.cervantes.jaxrs;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

/**
 * The refusals of a bearer token, with the {@code WWW-Authenticate} header RFC 6750 §3 requires of a resource server:
 * "if the protected resource request does not include authentication credentials or does not contain an access token
 * that enables access to the protected resource, the resource server MUST include the HTTP WWW-Authenticate response
 * header field". The header names the scheme and a code of §3.1, never a detail of the token: {@code error_description}
 * is left out, the reason is for the server's log.
 */
final class BearerChallenge {

    /** The realm is the authentication method MicroProfile JWT defines ({@code @LoginConfig(authMethod = "MP-JWT")}). */
    private static final String CHALLENGE = "Bearer realm=\"MP-JWT\"";

    private BearerChallenge() {
    }

    /** 401: the request has no token, so the answer has no error code ("SHOULD NOT include an error code", §3.1). */
    static Response authenticationRequired() {
        return refusal(Response.Status.UNAUTHORIZED, CHALLENGE);
    }

    /** 401: "the access token provided is expired, revoked, malformed, or invalid for other reasons". */
    static Response invalidToken() {
        return refusal(Response.Status.UNAUTHORIZED, CHALLENGE + ", error=\"invalid_token\"");
    }

    /** 403: "the request requires higher privileges than provided by the access token". */
    static Response insufficientScope() {
        return refusal(Response.Status.FORBIDDEN, CHALLENGE + ", error=\"insufficient_scope\"");
    }

    private static Response refusal(Response.Status status, String challenge) {
        return Response.status(status).header(HttpHeaders.WWW_AUTHENTICATE, challenge).build();
    }
}
