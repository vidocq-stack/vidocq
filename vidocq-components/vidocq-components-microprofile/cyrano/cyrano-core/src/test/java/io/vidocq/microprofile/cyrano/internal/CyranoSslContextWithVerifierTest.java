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
package io.vidocq.microprofile.cyrano.internal;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.net.URI;
import javax.net.ssl.SSLContext;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.junit.jupiter.api.Test;

/**
 * An {@code SSLContext} and a {@code HostnameVerifier} on one builder are refused when the client is built: the
 * transport cannot apply the verifier to the engines of a context it is given, and took the JDK trust store in its
 * place, so the trust the application chose was dropped without a word.
 */
class CyranoSslContextWithVerifierTest {

    @Path("/")
    public interface Api {
        @GET
        @Path("/simple")
        String get();
    }

    @Test
    void aContextWithAVerifierIsRefusedAtBuild() throws Exception {
        RestClientBuilder builder = RestClientBuilder.newBuilder()
                .baseUri(URI.create("https://localhost:1"))
                .sslContext(SSLContext.getDefault())
                .hostnameVerifier((_, _) -> true);
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> builder.build(Api.class));
        assertTrue(refused.getMessage().contains("sslContext") && refused.getMessage().contains("hostnameVerifier"),
                refused.getMessage());
    }

    @Test
    void aVerifierAloneOrAContextAloneIsBuilt() throws Exception {
        assertNotNull(RestClientBuilder.newBuilder().baseUri(URI.create("https://localhost:1"))
                .hostnameVerifier((_, _) -> true).build(Api.class));
        assertNotNull(RestClientBuilder.newBuilder().baseUri(URI.create("https://localhost:1"))
                .sslContext(SSLContext.getDefault()).build(Api.class));
    }
}
