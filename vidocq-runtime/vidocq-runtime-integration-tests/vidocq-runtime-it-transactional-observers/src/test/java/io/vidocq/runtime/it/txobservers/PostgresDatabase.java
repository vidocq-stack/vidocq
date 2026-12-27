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
package io.vidocq.runtime.it.txobservers;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A PostgreSQL server for one test class. Its settings go to an external configuration file, {@link #CONFIGURATION},
 * which wins over {@code vidocq.properties}. Registered before {@code @VidocqIntegrationTest}, so that the application
 * starts on it. Docker-gated: the class is skipped when Docker is not usable.
 */
final class PostgresDatabase implements BeforeAllCallback, AfterAllCallback {

    /** The file {@code vidocq.config.file} names, from the directory of the project, where the application starts. */
    static final String CONFIGURATION = "target/postgresql.properties";

    private PostgreSQLContainer server;

    @Override
    public void beforeAll(ExtensionContext context) throws IOException {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not usable here, skipping");
        server = new PostgreSQLContainer("postgres:16-alpine").withCommand("postgres", "-c", "fsync=off");
        server.start();
        Files.write(Path.of(CONFIGURATION), List.of(
                "vidocq.pool.url=" + server.getJdbcUrl(),
                "vidocq.pool.username=" + server.getUsername(),
                "vidocq.pool.password=" + server.getPassword()));
    }

    @Override
    public void afterAll(ExtensionContext context) throws IOException {
        if (server != null) {
            server.stop();
            Files.deleteIfExists(Path.of(CONFIGURATION));
        }
    }
}
