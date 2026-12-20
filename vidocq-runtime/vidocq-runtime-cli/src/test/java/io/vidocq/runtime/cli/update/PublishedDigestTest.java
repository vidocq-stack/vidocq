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
package io.vidocq.runtime.cli.update;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261221-48: {@code vidocq update} checks the downloaded CLI archive against the digest the repository publishes
 * next to it, before anything is unpacked. Against a local fake repository, never the network.
 */
class PublishedDigestTest {

    private static final String ZIP = "/io/vidocq/runtime/vidocq-runtime-cli/0.4.1/vidocq-runtime-cli-0.4.1-cli.zip";

    /** What the fake repository serves, by path. */
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();

    private HttpServer server;
    private String base;
    private byte[] archive;

    @TempDir
    Path dir;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = files.get(exchange.getRequestURI().getPath());
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        archive = cliZip();
        files.put(ZIP, archive);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Maven Central and the snapshot repository publish a {@code .sha1} next to each file. */
    @Test
    void anArchiveThatMatchesItsPublishedSha1IsInstalled() throws IOException {
        files.put(ZIP + ".sha1", hex("SHA-1", archive).getBytes(StandardCharsets.US_ASCII));

        Path installed = update();

        assertTrue(Files.isRegularFile(installed.resolve("bin/vidocq")));
    }

    /** A {@code .sha256} is preferred when the repository has one; a {@code .sha1} file may also name the file. */
    @Test
    void aPublishedSha256IsPreferredAndTheFileNameAfterTheDigestIsIgnored() throws IOException {
        files.put(ZIP + ".sha256", (hex("SHA-256", archive) + "  vidocq-runtime-cli-0.4.1-cli.zip\n")
                .getBytes(StandardCharsets.US_ASCII));
        files.put(ZIP + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));

        assertTrue(Files.isRegularFile(update().resolve("bin/vidocq")));
    }

    @Test
    void anArchiveThatDoesNotMatchIsRefusedBeforeItIsUnpacked() {
        files.put(ZIP + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));

        IOException refused = assertThrows(IOException.class, this::update);

        assertTrue(refused.getMessage().contains("does not match"), refused.getMessage());
        assertFalse(Files.exists(dir.resolve("cli/0.4.1")));
    }

    @Test
    void anArchiveWithoutAPublishedDigestIsRefused() {
        IOException refused = assertThrows(IOException.class, this::update);

        assertTrue(refused.getMessage().contains("no published checksum"), refused.getMessage());
        assertFalse(Files.exists(dir.resolve("cli/0.4.1")));
    }

    /** A digest file that holds anything but a digest of the right length is no digest. */
    @Test
    void aDigestFileThatIsNotADigestIsRefused() {
        files.put(ZIP + ".sha256", "<html>not found</html>".getBytes(StandardCharsets.US_ASCII));

        assertThrows(IOException.class, this::update);
        assertFalse(Files.exists(dir.resolve("cli/0.4.1")));
    }

    /** What {@code vidocq update} does with the archive: download, check, then install. */
    private Path update() throws IOException {
        try (HttpDownloads http = new HttpDownloads()) {
            Path zip = dir.resolve("download.zip");
            http.downloadVerified(base + ZIP, zip);
            return CliInstaller.install(zip, dir.resolve("cli"), "0.4.1", java.util.Optional.empty());
        }
    }

    private static byte[] cliZip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("bin/vidocq"));
            zip.write("#!/bin/sh\n".getBytes(StandardCharsets.US_ASCII));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static String hex(String algorithm, byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theDigestOfAFileIsItsHexadecimalForm() throws IOException {
        Path file = Files.write(dir.resolve("f"), archive);
        assertEquals(hex("SHA-256", archive), PublishedDigest.of(file, "SHA-256"));
    }
}
