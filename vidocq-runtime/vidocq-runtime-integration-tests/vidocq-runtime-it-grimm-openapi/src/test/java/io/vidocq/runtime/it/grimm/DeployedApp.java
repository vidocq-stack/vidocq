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

import io.vidocq.runtime.arquillian.VidocqContainerConfig;
import io.vidocq.runtime.arquillian.VidocqEmbeddedContainer;
import org.jboss.arquillian.container.spi.client.container.DeploymentException;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/** The application of the tests, started with its own configuration: {@link GreetingResource} and its fragment. */
final class DeployedApp implements AutoCloseable {

    private final VidocqEmbeddedContainer container = new VidocqEmbeddedContainer();
    private final HttpClient client = HttpClient.newHttpClient();
    private final JavaArchive archive;
    private final String base;

    /** Starts the application with {@code configuration}, the text of its {@code microprofile-config.properties}. */
    DeployedApp(String configuration) throws DeploymentException {
        archive = ShrinkWrap.create(JavaArchive.class, "vidocq-grimm-openapi-settings.jar")
                .addClasses(GreetingResource.class, ApiApplication.class)
                .addClass(GreetingResource.class.getName() + "$$GrimmModel")
                .addAsResource(new StringAsset(configuration), "META-INF/microprofile-config.properties");
        container.setup(new VidocqContainerConfig());
        HTTPContext http = container.deploy(archive).getContexts(HTTPContext.class).iterator().next();
        base = "http://" + http.getHost() + ":" + http.getPort();
    }

    HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** The OpenAPI document, in JSON. */
    String document() throws IOException, InterruptedException {
        return get("/openapi?format=json").body();
    }

    @Override
    public void close() throws DeploymentException {
        client.close();
        container.undeploy(archive);
    }
}
