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
package io.vidocq.runtime.it.jwt;

import io.vidocq.runtime.it.jwt.CervantesJwtIntegrationTest.SimpleResponse;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code restful} mount that scopes its resources by package keeps the JWT authentication filter and the
 * {@code @RolesAllowed} feature of Cervantes, which live in {@code io.vidocq.microprofile.cervantes.jaxrs} (BUG-20261204-15).
 * The package filter used to scope the {@code @Provider} classes too: {@code include-packages} set to the
 * application's package, or {@code exclude-packages} covering Cervantes, left both out, and a
 * {@code @RolesAllowed} method answered an anonymous caller.
 *
 * <p>Two declared mounts of the assembled runtime: {@code /api} includes the application's package only, and
 * {@code /split} excludes Cervantes' package. Their resource, {@link SecuredResource}, is {@code @RequestScoped} and
 * injects the {@code @RequestScoped} token: its {@code @PermitAll} method answering on both mounts shows that a
 * request scope is active, whichever request scope filter the mount keeps.</p>
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
class PackageScopedMountJwtIntegrationTest {

    /**
     * The mounts, read by the runtime from the deployment's {@code vidocq.properties}; {@code /elsewhere} serves a
     * package with no resource.
     */
    private static final String MOUNTS = """
            vidocq.http.mount.api.type=restful
            vidocq.http.mount.api.path=/api
            vidocq.http.mount.api.include-packages=io.vidocq.runtime.it.jwt
            vidocq.http.mount.split.type=restful
            vidocq.http.mount.split.path=/split
            vidocq.http.mount.split.exclude-packages=io.vidocq.microprofile.cervantes
            vidocq.http.mount.elsewhere.type=restful
            vidocq.http.mount.elsewhere.path=/elsewhere
            vidocq.http.mount.elsewhere.include-packages=io.vidocq.runtime.it.elsewhere
            """;

    @ArquillianResource
    private URL baseUrl;

    @Deployment
    public static JavaArchive createDeployment() {
        // The key pair and the mp.jwt.* properties of CervantesJwtIntegrationTest: one set for the whole JVM.
        return CervantesJwtIntegrationTest.createDeployment()
                .addAsResource(new StringAsset(MOUNTS), "vidocq.properties");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api", "/split"})
    void aRolesAllowedMethodRefusesAnAnonymousCaller(String mount) throws IOException {
        SimpleResponse response = get(mount + "/secured/admin", null);

        assertEquals(401, response.statusCode(), "no token on " + mount + ": " + response.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api", "/split"})
    void aRolesAllowedMethodRefusesATokenWithoutItsRole(String mount) throws Exception {
        String token = TestJwt.signRs256(CervantesJwtIntegrationTest.PRIVATE_KEY, CervantesJwtIntegrationTest.ISSUER,
                "alice", List.of("user"));

        SimpleResponse response = get(mount + "/secured/admin", token);

        assertEquals(403, response.statusCode(), "token without the role on " + mount + ": " + response.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api", "/split"})
    void aRolesAllowedMethodAnswersATokenWithItsRole(String mount) throws Exception {
        String token = TestJwt.signRs256(CervantesJwtIntegrationTest.PRIVATE_KEY, CervantesJwtIntegrationTest.ISSUER,
                "bob", List.of("admin"));

        SimpleResponse response = get(mount + "/secured/admin", token);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("name=bob"), response.body());
    }

    @Test
    void aRequestScopedResourceAnswersOnAFilteredMount() throws IOException {
        SimpleResponse response = get("/api/secured/public", null);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("public-ok"), response.body());
    }

    /**
     * A mount does not serve the resources of the packages it leaves out: the runtime tells them from the providers by
     * the annotations its index read in their class files.
     */
    @Test
    void aMountServesNoResourceOfAPackageItLeavesOut() throws IOException {
        SimpleResponse response = get("/elsewhere/secured/public", null);

        assertEquals(404, response.statusCode(), response.body());
    }

    private SimpleResponse get(String path, String bearerOrNull) throws IOException {
        return CervantesJwtIntegrationTest.httpGet(baseUrl, path, bearerOrNull);
    }
}
