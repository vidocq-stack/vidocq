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
package io.vidocq.runtime.it.grimm;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Arquillian end-to-end tests proving the full chain works inside a running vidocq deployment:
 * <ul>
 *   <li>Grimm serves the OpenAPI document at {@code /openapi} (extension A);</li>
 *   <li>the OpenAPI UI extension serves Swagger UI at {@code /openapi/ui} (extension B), same
 *       origin as the document.</li>
 * </ul>
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
class GrimmOpenApiUiIntegrationTest {

    @ArquillianResource
    private URL baseUrl;

    @Deployment
    public static JavaArchive createDeployment() {
        return ShrinkWrap.create(JavaArchive.class, "vidocq-grimm-openapi-it.jar")
                .addClass(GreetingResource.class)
                // Written by Grimm's processor (the codegen bundle of the extension): the runtime reads the
                // resource's part of the document from it instead of scanning the resource by reflection.
                .addClass(GreetingResource.class.getName() + "$$GrimmModel");
    }

    @Test
    void openApiDocumentIsServedAsJson() throws IOException {
        SimpleResponse r = httpGet("/openapi?format=json");
        assertEquals(200, r.statusCode());
        assertTrue(r.contentType() != null && r.contentType().contains("application/json"),
                "expected JSON content-type, got: " + r.contentType());
        assertTrue(r.body().contains("\"openapi\""), "OpenAPI doc must declare the openapi version");
        assertTrue(r.body().contains("/greet"), "OpenAPI doc must list the scanned /greet path");
    }

    @Test
    void swaggerUiIndexIsServed() throws IOException {
        SimpleResponse r = httpGet("/openapi/ui/");
        assertEquals(200, r.statusCode());
        assertTrue(r.contentType() != null && r.contentType().contains("text/html"),
                "expected HTML content-type, got: " + r.contentType());
        assertTrue(r.body().contains("swagger-ui"), "index.html must reference the swagger-ui assets");
    }

    /**
     * MicroProfile OpenAPI 4.1 §5.6 names the user interface {@code /openapi/ui}, without a slash. The page refers to its
     * assets by relative references, which a browser resolves against the last slash: the page has to be at
     * {@code /openapi/ui/} (BUG-20261205-42).
     */
    @ParameterizedTest
    @CsvSource({"/openapi/ui, ui/", "/openapi/ui?docExpansion=none, ui/?docExpansion=none"})
    void theUiWithoutTheLastSlashRedirectsToThePage(String path, String location) throws Exception {
        URI requested = URI.create(baseUrl.toString()).resolve(path);
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(requested).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(302, response.statusCode());
            assertEquals(location, response.headers().firstValue("Location").orElse(null));
            assertEquals("/openapi/ui/", requested.resolve(location).getPath());
        }
    }

    /** Only {@code /openapi} is the document (spec §5.1), not every path below it (BUG-20261205-42). */
    @Test
    void aPathBelowTheDocumentIsNotTheDocument() throws IOException {
        assertEquals(404, httpGet("/openapi/swagger-ui.css").statusCode());
        assertEquals(404, httpGet("/openapi/v1/anything").statusCode());
        assertEquals(200, httpGet("/openapi/").statusCode());
    }

    @Test
    void swaggerInitializerPointsAtOpenApi() throws IOException {
        SimpleResponse r = httpGet("/openapi/ui/swagger-initializer.js");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("/openapi?format=json"),
                "initializer must point Swagger UI at the Grimm OpenAPI document");
    }

    /**
     * Swagger UI sends the document's URL to validator.swagger.io unless {@code validatorUrl} is
     * {@code null}: the page served must ask nothing of another site (BUG-20261216-11,
     * BUG-20261216-08).
     */
    @Test
    void swaggerInitializerTurnsTheOnlineValidatorOff() throws IOException {
        SimpleResponse r = httpGet("/openapi/ui/swagger-initializer.js");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("validatorUrl: null"),
                "initializer must turn off the online validator, got: " + r.body());
    }

    @Test
    void swaggerUiBundleAssetIsServed() throws IOException {
        SimpleResponse r = httpGet("/openapi/ui/swagger-ui-bundle.js");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().length() > 1000, "the vendored bundle must be served from the classpath");
    }

    private SimpleResponse httpGet(String path) throws IOException {
        URL url = URI.create(baseUrl.toString()).resolve(path.substring(1)).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        int statusCode = conn.getResponseCode();
        String contentType = conn.getContentType();
        String body = "";
        InputStream is = statusCode < 400 ? conn.getInputStream() : conn.getErrorStream();
        if (is != null) {
            body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            is.close();
        }
        conn.disconnect();
        return new SimpleResponse(statusCode, contentType, body);
    }

    private record SimpleResponse(int statusCode, String contentType, String body) {}
}
