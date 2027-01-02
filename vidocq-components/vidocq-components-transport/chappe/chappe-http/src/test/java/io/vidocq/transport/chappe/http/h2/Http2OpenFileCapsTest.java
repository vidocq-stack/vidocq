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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.SETTINGS_INITIAL_WINDOW_SIZE;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.TYPE_RST_STREAM;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.endOf;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.status;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.windowUpdate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Semaphore;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.OpenFile;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.testsupport.h2.H2Peer;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A handler that opens a file for its response takes its place in {@code request.openFiles()}, which holds the places
 * of its connection (16 over HTTP/2) and of its server: a stream that finds none free gets {@code 503} at once, holding
 * nothing, and the place of a file comes back when its body ends, however it ends (BUG-20270102-06).
 */
@Timeout(60)
class Http2OpenFileCapsTest {

    private static final Duration ROOMY = Duration.ofSeconds(3);
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final int FILE_BYTES = 1_000;

    @TempDir
    Path dir;

    /** A handler that opens the file, and answers {@code 503} when the request has no place free for it. */
    private Handler filesHandler() throws IOException {
        Path file = Files.write(dir.resolve("file.bin"), new byte[FILE_BYTES]);
        return request -> {
            try {
                return Response.ok(
                        OpenFile.open(file.toRealPath(), request.openFiles()).body());
            } catch (OpenFiles.ExhaustedException _) {
                return Response.of(StatusCode.SERVICE_UNAVAILABLE);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
    }

    private static int streamId(int index) {
        return 2 * index + 1;
    }

    @Test
    void aStreamPastTheFilesOfItsConnectionGets503WhileTheOthersWaitForTheirWindow() throws Exception {
        try (var peer =
                new H2Peer(filesHandler(), Http2SlowPeerTest.config(ROOMY, ROOMY), SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            int files = Http2Connection.MAX_OPEN_FILE_BODIES;
            for (int i = 0; i < files; i++) peer.send(H2Wire.headers(streamId(i), true, H2Wire.get()));
            for (int i = 0; i < files; i++) {
                assertNotNull(peer.await(status(streamId(i), "200"), WAIT), "stream " + streamId(i) + " is served");
            }

            peer.send(H2Wire.headers(streamId(files), true, H2Wire.get()));

            assertNotNull(
                    peer.await(status(streamId(files), "503"), WAIT),
                    "the stream past the 16 files of its connection is refused at once");
        }
    }

    @Test
    void theFileOfAResetStreamGivesItsPlaceBack() throws Exception {
        try (var peer =
                new H2Peer(filesHandler(), Http2SlowPeerTest.config(ROOMY, ROOMY), SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            int full = Http2Connection.MAX_OPEN_FILE_BODIES;
            for (int i = 0; i < full; i++) peer.send(H2Wire.headers(streamId(i), true, H2Wire.get()));
            for (int i = 0; i < full; i++) assertNotNull(peer.await(status(streamId(i), "200"), WAIT));
            peer.send(H2Wire.headers(streamId(full), true, H2Wire.get()));
            assertNotNull(peer.await(status(streamId(full), "503"), WAIT), "every place is taken");

            peer.send(H2Wire.frame(
                    TYPE_RST_STREAM,
                    0,
                    streamId(0),
                    ByteBuffer.allocate(4).putInt(H2Peer.CANCEL).array()));

            // the handler of the reset stream wakes, and its response is released: its place comes back
            int next = full + 1;
            boolean served = false;
            for (int attempt = 0; attempt < 200 && !served; attempt++, next++) {
                peer.send(H2Wire.headers(streamId(next), true, H2Wire.get()));
                served = peer.await(status(streamId(next), "200"), Duration.ofMillis(50)) != null;
            }
            assertTrue(served, "the place of the reset stream is free again, once its body was released");
        }
    }

    @Test
    void theFilesOfEndedStreamsGiveTheirPlacesBackSoManyStreamsInARowAreServed() throws Exception {
        try (var peer = new H2Peer(filesHandler(), Http2SlowPeerTest.config(ROOMY, ROOMY))) {
            int streams = 3 * Http2Connection.MAX_OPEN_FILE_BODIES;
            for (int i = 0; i < streams; i++) {
                peer.send(H2Wire.headers(streamId(i), true, H2Wire.get()));
                assertNotNull(peer.await(endOf(streamId(i)), WAIT), "stream " + streamId(i) + " ends");
                assertEquals(FILE_BYTES, peer.dataBytes(streamId(i)));
            }
        }
    }

    @Test
    void aStreamPastTheFilesOfItsServerGets503WhateverItsConnection() throws Exception {
        var serverPlaces = new Semaphore(2);
        try (var peer = new H2Peer(
                filesHandler(),
                Http2SlowPeerTest.config(ROOMY, ROOMY),
                OpenFiles.of(serverPlaces),
                SETTINGS_INITIAL_WINDOW_SIZE,
                0)) {
            for (int i = 0; i < 2; i++) peer.send(H2Wire.headers(streamId(i), true, H2Wire.get()));
            for (int i = 0; i < 2; i++) assertNotNull(peer.await(status(streamId(i), "200"), WAIT));
            assertEquals(0, serverPlaces.availablePermits());

            peer.send(H2Wire.headers(streamId(2), true, H2Wire.get()));
            assertNotNull(peer.await(status(streamId(2), "503"), WAIT), "the server holds 2 files open, no more");

            peer.send(windowUpdate(streamId(0), FILE_BYTES));
            assertNotNull(peer.await(endOf(streamId(0)), WAIT));
            int next = 3;
            boolean served = false;
            for (int attempt = 0; attempt < 200 && !served; attempt++, next++) {
                peer.send(H2Wire.headers(streamId(next), true, H2Wire.get()));
                served = peer.await(status(streamId(next), "200"), Duration.ofMillis(50)) != null;
            }
            assertTrue(served, "a file that ended gave its place back");
        }
    }
}
