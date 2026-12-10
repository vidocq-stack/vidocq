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
package io.vidocq.chappe.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * A gRPC-Web handler over HTTP/1.1 that throws ends its call {@code INTERNAL} with a fixed message: the exception's
 * own message stays on the server (BUG-20261210-3).
 */
class GrpcWebFailureMessageTest {

    private static final String SECRET = "jdbc:postgresql://db.internal:5432/orders password=s3cret";

    @Test
    void theMessageOfAnExceptionOfTheHandlerIsNotSent() throws Exception {
        String trailers = callAndReadTrailers(new byte[0], _ -> {
            throw new IllegalStateException(SECRET);
        });

        assertTrue(trailers.contains("grpc-status:13"), trailers);
        assertTrue(trailers.contains("grpc-message:internal error"), trailers);
        assertFalse(trailers.contains("s3cret"), trailers);
    }

    @Test
    void theMessageOfAnErrorOfTheHandlerIsNotSent() throws Exception {
        String trailers = callAndReadTrailers(new byte[0], _ -> {
            throw new NoSuchMethodError(SECRET);
        });

        assertTrue(trailers.contains("grpc-message:internal error"), trailers);
        assertFalse(trailers.contains("s3cret"), trailers);
    }

    @Test
    void theMessageOfARequestTheCallCannotReadIsSent() throws Exception {
        byte[] compressedFrame = {1, 0, 0, 0, 0};

        String trailers = callAndReadTrailers(compressedFrame, GrpcCall::receive);

        assertTrue(trailers.contains("compressed inbound message not supported"), trailers);
    }

    /**
     * A handler that catches the refusal of a frame and reads again gets the same refusal: the read past the refused
     * prefix took the next bytes for one (BUG-20261210-76).
     */
    @Test
    void aReadAfterARefusedFrameIsRefusedTheSameWay() throws Exception {
        byte[] compressedFrame = {1, 0, 0, 0, 0};

        String trailers = callAndReadTrailers(compressedFrame, call -> {
            try {
                call.receive();
            } catch (IOException _) {
                // the handler goes on, and reads again
            }
            call.receive();
        });

        assertTrue(trailers.contains("compressed inbound message not supported"), trailers);
    }

    /** A length of 2^31 or more is a truncated frame, not an exception of the call (BUG-20261210-75). */
    @Test
    void aLengthPastTheBodyIsATruncatedFrame() throws Exception {
        byte[] hugeLength = {0, (byte) 0x80, 0, 0, 0};

        String trailers = callAndReadTrailers(hugeLength, GrpcCall::receive);

        assertTrue(trailers.contains("grpc-message:truncated gRPC payload"), trailers);
    }

    /** A text body that is not base64 ends the call saying so; it threw out of the call's constructor. */
    @Test
    void aTextBodyThatIsNotBase64IsRefused() throws Exception {
        Router router =
                Router.builder().grpcWeb("/svc/Method", GrpcCall::receive).build();
        Response response = router.handle(new GrpcWebRequest(
                Body.of("not base64 !".getBytes(StandardCharsets.US_ASCII)), "application/grpc-web-text"));

        String trailers;
        try (InputStream in = response.body().asInputStream()) {
            trailers = new String(Base64.getDecoder().decode(in.readAllBytes()), StandardCharsets.ISO_8859_1)
                    .replace(": ", ":");
        }
        assertTrue(trailers.contains("grpc-message:gRPC-Web text body is not valid base64"), trailers);
    }

    private static String callAndReadTrailers(byte[] body, GrpcHandler handler) throws Exception {
        Router router = Router.builder().grpcWeb("/svc/Method", handler).build();
        Response response = router.handle(new GrpcWebRequest(body));
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).replace(": ", ":");
        }
    }

    /** A gRPC-Web {@code POST} over HTTP/1.1. */
    private record GrpcWebRequest(Body body, String contentType) implements Request {

        /** Binary mode. */
        GrpcWebRequest(byte[] content) {
            this(Body.of(content), "application/grpc-web");
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.POST;
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/svc/Method");
        }

        @Override
        public String path() {
            return "/svc/Method";
        }

        @Override
        public String query() {
            return null;
        }

        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public Headers headers() {
            return Headers.of("Content-Type", contentType);
        }

        @Override
        public Map<String, String> pathParams() {
            return Map.of();
        }

        @Override
        public Map<String, String> queryParams() {
            return Map.of();
        }
    }
}
