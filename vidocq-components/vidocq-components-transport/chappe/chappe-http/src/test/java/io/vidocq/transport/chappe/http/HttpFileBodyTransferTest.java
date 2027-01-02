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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.OpenFile;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A file body is sent with {@code sendfile} over a plain socket, from the descriptor of a file the handler opened, or
 * from its path when the body opens it itself; the open file gives its place back once the response was written
 * (BUG-20270102-06).
 */
@Timeout(60)
class HttpFileBodyTransferTest {

    private static final int SIZE = 3 * 1024 * 1024;

    @TempDir
    Path dir;

    private byte[] content() {
        byte[] bytes = new byte[SIZE];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) ('a' + i % 26);
        return bytes;
    }

    @Test
    void anOpenFileIsSentFromItsDescriptorAndGivesItsPlaceBack() throws Exception {
        byte[] content = content();
        Path file = Files.write(dir.resolve("f.bin"), content);
        var places = new Semaphore(1);
        Handler handler =
                _ -> Response.ok(OpenFile.open(file, OpenFiles.of(places)).body());

        byte[] response = exchange(handler);

        assertBody(content, response);
        awaitPlace(places);
    }

    @Test
    void aFileReplacedAfterItWasOpenedIsSentAsItWas() throws Exception {
        byte[] content = content();
        Path file = Files.write(dir.resolve("f.bin"), content);
        Path other = Files.write(dir.resolve("other.bin"), new byte[SIZE]);
        Handler handler = _ -> {
            var response =
                    Response.ok(OpenFile.open(file, OpenFiles.unlimited()).body());
            Files.delete(file);
            Files.move(other, file);
            return response;
        };

        assertBody(content, exchange(handler));
    }

    @Test
    void aBodyThatOpensItsPathIsSentFromIt() throws Exception {
        byte[] content = content();
        Path file = Files.write(dir.resolve("f.bin"), content);

        assertBody(content, exchange(_ -> Response.ok(Body.ofFile(file))));
    }

    private static void assertBody(byte[] expected, byte[] response) {
        String text = new String(response, 0, Math.min(response.length, 64), StandardCharsets.ISO_8859_1);
        assertTrue(text.startsWith("HTTP/1.1 200 "), text);
        int body = indexOfBlankLine(response) + 4;
        assertEquals(expected.length, response.length - body, "the whole file");
        for (int i = 0; i < expected.length; i += 4099) assertEquals(expected[i], response[body + i], "byte " + i);
        assertEquals(expected[expected.length - 1], response[response.length - 1]);
    }

    private static int indexOfBlankLine(byte[] bytes) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') return i;
        }
        throw new AssertionError("no end of head");
    }

    private static void awaitPlace(Semaphore places) throws InterruptedException {
        for (int i = 0; i < 400 && places.availablePermits() == 0; i++) {
            Thread.sleep(25); // NOSONAR java:S2925 - the server gives the place back after the client read the end
        }
        assertEquals(1, places.availablePermits(), "the place of the file is free again");
    }

    private static byte[] exchange(Handler handler) throws IOException {
        try (var server = ServerSocketChannel.open()) {
            server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (var client = new Socket(
                            InetAddress.getLoopbackAddress(), server.socket().getLocalPort());
                    var accepted = server.accept()) {
                client.setSoTimeout(20_000);
                var http = new HttpConnection(accepted, handler, ServerConfig.DEFAULT);
                Thread.ofVirtual().start(http::run);
                client.getOutputStream()
                        .write("GET /f HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                                .getBytes(StandardCharsets.ISO_8859_1));
                client.getOutputStream().flush();
                return client.getInputStream().readAllBytes();
            }
        }
    }
}
