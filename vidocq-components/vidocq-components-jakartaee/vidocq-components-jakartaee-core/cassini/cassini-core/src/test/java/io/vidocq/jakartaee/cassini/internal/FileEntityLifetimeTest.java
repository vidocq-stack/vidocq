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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code java.io.File} entity is a temporary file that lives as long as the request that read it: deleted once the
 * request ends, and at once when the copy fails. It was only registered with {@code deleteOnExit}, so the uploads
 * of a running server added up on disk, and a copy that failed left its partial file for good
 * (vidocq-security-scans#132, scan finding {@code 20261203-F20}).
 */
class FileEntityLifetimeTest {

    private static final Annotation[] NONE = new Annotation[0];
    private static final String BODY = "file body";

    /** What the resource saw during the request. */
    static volatile File received;
    static volatile boolean existedDuringRequest;
    static volatile java.nio.file.Path keptAt;

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void reset() {
        received = null;
        existedDuringRequest = false;
        keptAt = null;
    }

    @Path("/files")
    public static class UploadResource {
        @POST @Path("/up") @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        public void up(File file) {
            received = file;
            existedDuringRequest = file.exists();
        }

        @POST @Path("/echo") @Consumes(MediaType.APPLICATION_OCTET_STREAM) @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public File echo(File file) {
            received = file;
            return file;
        }

        @POST @Path("/keep") @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        public void keep(File file) throws IOException {
            received = file;
            java.nio.file.Path target = Files.createTempFile("kept-", ".bin");
            keptAt = Files.move(file.toPath(), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    void theFileOfARequestEntityIsDeletedOnceTheRequestEnds() {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/files/up", MediaType.APPLICATION_OCTET_STREAM, BODY));

        assertEquals(204, exchange.status());
        assertTrue(existedDuringRequest, "the resource method reads the file");
        assertFalse(received.exists(), "the file is gone once the request ends: " + received);
    }

    @Test
    void aFileReturnedAsTheResponseIsWrittenBeforeItIsDeleted() {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/files/echo", MediaType.APPLICATION_OCTET_STREAM, BODY));

        assertEquals(200, exchange.status());
        assertEquals(BODY, exchange.responseText());
        assertFalse(received.exists(), "the file is gone once the request ends: " + received);
    }

    @Test
    void aFileTheApplicationMovesIsKept() throws IOException {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/files/keep", MediaType.APPLICATION_OCTET_STREAM, BODY));
        try {
            assertEquals(204, exchange.status());
            assertFalse(received.exists());
            assertEquals(BODY, Files.readString(keptAt));
        } finally {
            Files.deleteIfExists(keptAt);
        }
    }

    @Test
    void aCopyThatFailsLeavesNoFile() throws IOException {
        Set<String> before = uploads();
        InputStream failing = new SequenceInputStream(new ByteArrayInputStream(new byte[64 * 1024]), new InputStream() {
            @Override public int read() throws IOException { throw new IOException("client gone"); }
            @Override public int read(byte[] b, int off, int len) throws IOException { return read(); }
        });
        var reader = new MessageBodyRegistry.FileReader();
        var headers = new MultivaluedHashMap<String, String>();

        IOException thrown = assertThrows(IOException.class, () -> reader.readFrom(File.class, File.class, NONE,
                MediaType.APPLICATION_OCTET_STREAM_TYPE, headers, failing));

        assertEquals("client gone", thrown.getMessage());
        Set<String> left = uploads();
        left.removeAll(before);
        assertEquals(Set.of(), left, "the partial file is deleted");
    }

    @Test
    void outsideARequestTheFileIsTheCallers() throws IOException {
        File file = new MessageBodyRegistry.FileReader().readFrom(File.class, File.class, NONE,
                MediaType.APPLICATION_OCTET_STREAM_TYPE, new MultivaluedHashMap<>(),
                new ByteArrayInputStream(BODY.getBytes(StandardCharsets.UTF_8)));
        try {
            assertEquals(BODY, Files.readString(file.toPath()));
        } finally {
            Files.deleteIfExists(file.toPath());
        }
    }

    private static Set<String> uploads() throws IOException {
        try (Stream<java.nio.file.Path> files = Files.list(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")))) {
            Set<String> names = new HashSet<>();
            files.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("cassini-upload-")).forEach(names::add);
            return names;
        }
    }

    private static InMemoryExchange dispatch(InMemoryExchange exchange) {
        CassiniStack.Builder builder = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(UploadResource.class);
            }
        });
        builder.build().adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }
}
