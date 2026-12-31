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
package io.vidocq.microprofile.cervantes.cdi.internal;

import io.vidocq.microprofile.cervantes.cdi.JsonWebTokenContext;
import io.vidocq.microprofile.cervantes.internal.DefaultJsonWebToken;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Produces;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * CDI producer of the {@code @RequestScoped JsonWebToken} principal (MicroProfile JWT 2.2).
 *
 * <p>Expose the validated token of the current request (via {@link JsonWebTokenContext}). When there is no
 * token (anonymous request), produces an anonymous principal without claims rather than {@code null}
 * (not allowed for a normal-scoped bean).</p>
 */
@ApplicationScoped
public class JsonWebTokenProducer {

    @Produces
    @RequestScoped
    public JsonWebToken currentToken(JsonWebTokenContext context) {
        return context.current().orElseGet(DefaultJsonWebToken::anonymous);
    }
}
