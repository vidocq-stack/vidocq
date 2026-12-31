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
package io.vidocq.transport.chappe.files;

import static io.vidocq.transport.chappe.files.StaticFileHandlerNotModifiedTest.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code ETag} of a sidecar names its bytes, but the request path pays for reading them only within a bound: a
 * sidecar up to {@link StaticFileHandler#MAX_HASHED_SIDECAR_BYTES} is hashed once, whatever the spelling that finds
 * it and however many requests ask for it at once; a larger one, or one past the tags the handler keeps, is tagged by
 * its time and size without a byte read. Reading and hashing a large sidecar at each {@code HEAD} made every
 * request of a few bytes cost a full read of the file (BUG-20261211-53).
 */
@Timeout(60)
class StaticFileHandlerSidecarTagTest {

    private static final long TIME = 1_700_000_000_000L;

    @TempDir
    Path root;

    @Test
    void aSidecarPastTheHashedSizeIsTaggedByItsTimeAndSizeWithoutBeingRead() throws Exception {
        int size = StaticFileHandler.MAX_HASHED_SIDECAR_BYTES + 1;
        sidecar("big.js", size);
        var handler = handler();

        String etag = etag(handler, "/big.js");

        assertEquals(cheapTag(size), etag);
        assertEquals(0, handler.sidecarHashes(), "no byte of it is read for its tag");
    }

    @Test
    void theAliasesOfOneSidecarShareOneTag() throws Exception {
        sidecar("app.js", 64);
        Files.createSymbolicLink(root.resolve("alias.js"), root.resolve("app.js"));
        Files.createSymbolicLink(root.resolve("alias.js.br"), root.resolve("app.js.br"));
        var handler = handler();

        String direct = etag(handler, "/app.js");
        String aliased = etag(handler, "/alias.js");
        etag(handler, "/APP.js"); // another file on a case-sensitive disk, the same one on a case-insensitive disk

        assertEquals(direct, aliased);
        assertEquals(1, handler.sidecarTagCount(), "one entry for the file the spellings find");
        assertEquals(1, handler.sidecarHashes());
    }

    @Test
    void concurrentFirstRequestsHashTheSidecarOnce() throws Exception {
        sidecar("app.js", 64 * 1024);
        var handler = handler();
        var start = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 32; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await(10, TimeUnit.SECONDS);
                    etag(handler, "/app.js");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        start.countDown();
        for (Thread thread : threads) thread.join();

        assertEquals(1, handler.sidecarHashes());
    }

    @Test
    void pastTheTagsItKeepsTheHandlerNeverHashes() throws Exception {
        sidecar("a.js", 64);
        sidecar("b.js", 64);
        var handler = (StaticFileHandler) StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .sidecarTagLimit(1)
                .build();

        etag(handler, "/a.js");
        String second = etag(handler, "/b.js");
        etag(handler, "/b.js");

        assertEquals(1, handler.sidecarHashes(), "b.js is never read for its tag");
        assertEquals(cheapTag(64), second);
    }

    private StaticFileHandler handler() {
        return (StaticFileHandler) StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .build();
    }

    /** {@code name} and its {@code .br} sidecar of {@code size} bytes, both modified at {@link #TIME}. */
    private void sidecar(String name, int size) throws Exception {
        Files.writeString(root.resolve(name), "original");
        Path sidecar = root.resolve(name + ".br");
        Files.write(sidecar, new byte[size]);
        Files.setLastModifiedTime(sidecar, FileTime.fromMillis(TIME));
    }

    private static String etag(StaticFileHandler handler, String path) throws Exception {
        Response response = handler.handle(get(path, "Accept-Encoding", "br"));
        String etag = response.headers().firstOrNull("ETag");
        assertTrue(response.status().code() == 404 || etag != null, path);
        return etag;
    }

    /** The tag of a sidecar of {@code size} bytes modified at {@link #TIME}, never read. */
    private static String cheapTag(long size) {
        return "\"" + Long.toHexString(TIME) + "-" + Long.toHexString(size) + "-br\"";
    }
}
