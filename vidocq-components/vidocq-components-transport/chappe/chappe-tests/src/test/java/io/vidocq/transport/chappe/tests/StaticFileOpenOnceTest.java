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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.files.StaticFileHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A static file is opened once, when its path was checked, and sent from that descriptor; the files a server holds open
 * that way are counted, and a request past {@code maxOpenFiles} gets {@code 503} (BUG-20270102-06).
 */
@Timeout(60)
class StaticFileOpenOnceTest {

    private static final int BIG = 16 * 1024 * 1024;

    @TempDir
    Path base;

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private Path root() throws IOException {
        return Files.createDirectories(base.resolve("root"));
    }

    @Test
    void aFileReplacedByALinkAfterItWasFoundIsSentAsItWasOverHttp1() throws Exception {
        Path root = root();
        byte[] inside = new byte[BIG];
        Arrays.fill(inside, (byte) 'i');
        Path file = Files.write(root.resolve("big.bin"), inside);
        Path outside = Files.writeString(base.resolve("outside.txt"), "outside the root");
        assumeTrue(canLink(base), "symbolic links are needed");
        Handler files = StaticFileHandler.of(root);
        // the file is replaced after the handler found it, before the response is written
        Handler swapping = request -> {
            var response = files.handle(request);
            Files.delete(file);
            Files.createSymbolicLink(file, outside);
            return response;
        };
        server = Server.builder().port(0).handler(swapping).build();
        server.start();

        HttpResponse<byte[]> response = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/big.bin"))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertEquals(BIG, response.body().length, "the file that was found, whole");
        assertEquals('i', response.body()[0]);
        assertEquals('i', response.body()[BIG - 1]);
    }

    @Test
    void aRequestPastTheFilesTheServerMayHoldOpenGets503AndIsServedOnceOneEnds() throws Exception {
        Path root = root();
        Files.write(root.resolve("big.bin"), new byte[BIG]);
        Files.writeString(root.resolve("small.txt"), "small");
        server = Server.builder()
                .port(0)
                .maxOpenFiles(1)
                .handler(StaticFileHandler.of(root))
                .build();
        server.start();

        try (var slow = new Socket()) {
            slow.setReceiveBufferSize(4096);
            slow.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5000);
            slow.getOutputStream()
                    .write("GET /big.bin HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            slow.getOutputStream().flush();
            InputStream in = slow.getInputStream();
            assertTrue(new String(in.readNBytes(12), StandardCharsets.US_ASCII).startsWith("HTTP/1.1 200"));
            // the client reads no more: the server keeps the file open, waiting for it

            assertEquals(503, status("/small.txt"), "the one place is taken by the file of the slow client");
        }

        assertEquals(200, awaitStatus("/small.txt"), "once the slow client left, its place is free");
    }

    private int status(String path) throws Exception {
        return HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
                                .build(),
                        HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    private int awaitStatus(String path) throws Exception {
        int status = 0;
        for (int i = 0; i < 200; i++) {
            status = status(path);
            if (status != 503) return status;
            Thread.sleep(50); // NOSONAR java:S2925 - polls the server, which gives the place back when it notices
        }
        return status;
    }

    private static boolean canLink(Path dir) {
        Path probe = dir.resolve("probe-link");
        try {
            Files.createSymbolicLink(probe, dir);
            Files.delete(probe);
            return true;
        } catch (IOException | UnsupportedOperationException _) {
            return false;
        }
    }
}
