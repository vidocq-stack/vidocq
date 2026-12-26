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
package io.vidocq.runtime.it.chaos;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * An H2 server in a process of its own, which a test kills as a machine that goes down would, and starts again on the
 * same port and the same files. Registered before {@code @VidocqTest}, so that the application starts on it.
 */
final class DatabaseServer implements BeforeAllCallback, AfterAllCallback {

    private static final String URL_KEY = "vidocq.pool.url";
    private static final Pattern LISTENING = Pattern.compile("TCP server running at tcp://\\S*:(\\d+)");

    private static Path directory;
    private static int port;
    private static Process process;

    @Override
    public void beforeAll(ExtensionContext context) throws IOException {
        Path build = Files.createDirectories(Path.of("target"));
        directory = Files.createTempDirectory(build, "database-");
        port = 0;
        start();
        // Commits reach the files at once: what the server has answered survives its kill.
        System.setProperty(URL_KEY, "jdbc:h2:tcp://127.0.0.1:" + port
                + "/chaos;LOCK_TIMEOUT=600000;WRITE_DELAY=0");
    }

    @Override
    public void afterAll(ExtensionContext context) throws InterruptedException {
        System.clearProperty(URL_KEY);
        kill();
    }

    /** Starts the server and returns once it listens. */
    static void start() throws IOException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", driverJar(),
                "org.h2.tools.Server", "-tcp", "-tcpPort", Integer.toString(port), "-ifNotExists",
                "-baseDir", directory.toAbsolutePath().toString()));
        process = new ProcessBuilder(command).redirectErrorStream(true).start();
        BufferedReader output = process.inputReader();
        StringBuilder said = new StringBuilder();
        String line;
        while ((line = output.readLine()) != null) {
            said.append(line).append(System.lineSeparator());
            Matcher listening = LISTENING.matcher(line);
            if (listening.find()) {
                port = Integer.parseInt(listening.group(1));
                Thread.ofVirtual().start(() -> drain(output));
                return;
            }
        }
        throw new IllegalStateException("The database server did not start: " + said);
    }

    /** Kills the server, without a word to its clients, and returns once its process is gone. */
    static void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    private static void drain(BufferedReader output) {
        try (output) {
            while (output.readLine() != null) {
                // nothing to keep
            }
        } catch (IOException e) {
            // the server was killed while it was read
        }
    }

    /** The jar of the driver, which holds the server too, as the test run resolved it. */
    private static String driverJar() {
        URL server = DatabaseServer.class.getClassLoader().getResource("org/h2/tools/Server.class");
        if (server != null) {
            try {
                if (server.openConnection() instanceof JarURLConnection jar) {
                    return new File(jar.getJarFileURL().toURI()).getAbsolutePath();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (URISyntaxException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("The H2 jar is not among the resources of the test: " + server);
    }
}
