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
package io.vidocq.transport.chappe.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link OpenFile}: a file opened once, counted from its opening, and read through the descriptor it holds. */
class OpenFileTest {

    @TempDir
    Path dir;

    private Path file() throws IOException {
        return Files.writeString(dir.resolve("f.txt"), "0123456789");
    }

    @Test
    void theFileIsReadFromItsDescriptorWhateverBecomesOfItsName() throws Exception {
        Path file = file();
        try (OpenFile open = OpenFile.open(file, OpenFiles.unlimited())) {
            Files.delete(file);
            Files.writeString(file, "another file");

            assertEquals(10, open.size());
            assertEquals("0123456789", new String(open.inputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aLinkAtTheLastSegmentIsNotFollowed() throws Exception {
        Path file = file();
        Path link = dir.resolve("link.txt");
        try {
            Files.createSymbolicLink(link, file);
        } catch (IOException | UnsupportedOperationException _) {
            assumeTrue(false, "symbolic links are needed");
        }
        var permits = new Semaphore(1);

        assertThrows(IOException.class, () -> OpenFile.open(link, OpenFiles.of(permits)));

        assertEquals(1, permits.availablePermits(), "a file that did not open holds no place");
    }

    @Test
    void aMissingFileHoldsNoPlace() {
        var permits = new Semaphore(1);

        assertThrows(IOException.class, () -> OpenFile.open(dir.resolve("absent"), OpenFiles.of(permits)));

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void noFreePlaceOpensNothing() throws Exception {
        Path file = file();
        var permits = new Semaphore(0);

        assertThrows(OpenFiles.ExhaustedException.class, () -> OpenFile.open(file, OpenFiles.of(permits)));
    }

    @Test
    void theFileHoldsItsPlaceUntilItIsClosed() throws Exception {
        var permits = new Semaphore(1);
        OpenFile open = OpenFile.open(file(), OpenFiles.of(permits));
        assertEquals(0, permits.availablePermits());

        open.close();
        open.close();

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void theBodyOwnsTheFileAndItsReleaseClosesIt() throws Exception {
        var permits = new Semaphore(1);
        OpenFile open = OpenFile.open(file(), OpenFiles.of(permits));
        Body body = open.body();

        assertEquals(10, body.contentLength());
        body.release();
        body.release();

        assertEquals(1, permits.availablePermits());
        assertThrows(IOException.class, () -> open.inputStream().read());
    }

    @Test
    void closingTheStreamOfTheBodyClosesTheFile() throws Exception {
        var permits = new Semaphore(1);
        Body body = OpenFile.open(file(), OpenFiles.of(permits)).body();

        try (InputStream in = body.asInputStream()) {
            assertEquals("0123456789", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(0, permits.availablePermits());
        }

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void theStreamOfTheFileItselfLeavesItOpen() throws Exception {
        var permits = new Semaphore(1);
        try (OpenFile open = OpenFile.open(file(), OpenFiles.of(permits))) {
            try (InputStream in = open.inputStream()) {
                assertEquals('0', in.read());
            }
            assertEquals(0, permits.availablePermits());
            assertEquals("0123456789", new String(open.inputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void severalStreamsReadTheSameFileAtOnceByPosition() throws Exception {
        try (OpenFile open = OpenFile.open(file(), OpenFiles.unlimited())) {
            InputStream a = open.inputStream();
            InputStream b = open.inputStream();

            assertEquals('0', a.read());
            assertEquals('0', b.read());
            assertArrayEquals("123".getBytes(StandardCharsets.UTF_8), a.readNBytes(3));
            assertArrayEquals("123".getBytes(StandardCharsets.UTF_8), b.readNBytes(3));
            assertEquals(6, a.available());
            assertEquals(0, a.read(new byte[0], 0, 0));
            a.readAllBytes();
            assertEquals(-1, a.read());
        }
    }

    @Test
    void aFileThatShrankEndsItsStreamInsteadOfFailing() throws Exception {
        Path file = file();
        try (OpenFile open = OpenFile.open(file, OpenFiles.unlimited())) {
            Files.writeString(file, "01");

            assertEquals("01", new String(open.inputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void thePathAndTheChannelOfTheBodyAreThoseOfTheFile() throws Exception {
        Path file = file();
        try (OpenFile open = OpenFile.open(file, OpenFiles.unlimited())) {
            var body = (FileBody) open.body();

            assertEquals(file, body.path());
            assertEquals(0, body.offset());
            assertEquals(10, body.heldChannel().size());
            assertNull(((FileBody) Body.ofFile(file)).heldChannel());
            body.release();
        }
    }
}
