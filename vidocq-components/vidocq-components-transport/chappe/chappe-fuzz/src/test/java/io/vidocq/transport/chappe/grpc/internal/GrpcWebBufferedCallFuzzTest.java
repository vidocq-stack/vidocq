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
package io.vidocq.transport.chappe.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * A gRPC-Web request over HTTP/1.1: its {@code grpc-timeout} and its body, binary or base64. The first byte of the input
 * picks the mode and the length of the header value, which follows it; the rest is the body. A body is refused with an
 * {@link IOException}, at every later read too, and no message passes the maximum.
 */
class GrpcWebBufferedCallFuzzTest {

    @FuzzTest(maxDuration = "1m")
    void receive(byte[] input) throws IOException {
        if (input.length == 0) {
            return;
        }
        var mode = (input[0] & 0x80) == 0 ? GrpcWebDispatch.Mode.BINARY : GrpcWebDispatch.Mode.TEXT;
        int split = Math.min(1 + (input[0] & 0x0F), input.length);
        var timeout = new String(input, 1, split - 1, StandardCharsets.ISO_8859_1);
        var request = request(
                Headers.builder().add("grpc-timeout", timeout).build(), Arrays.copyOfRange(input, split, input.length));
        var call = new GrpcWebBufferedCall(request, new ByteArrayOutputStream(), mode);
        call.deadline();
        try {
            for (var message = call.receive(); message != null; message = call.receive()) {
                assertTrue(message.length <= GrpcWebBufferedCall.MAX_MESSAGE_SIZE, "message past the maximum");
            }
        } catch (IOException _) {
            assertThrows(IOException.class, call::receive, "a refused body was read on");
        }
    }

    private static Request request(Headers headers, byte[] body) {
        return new Request() {
            @Override
            public HttpMethod method() {
                return HttpMethod.POST;
            }

            @Override
            public URI uri() {
                return URI.create("/fuzz.Service/Method");
            }

            @Override
            public String path() {
                return uri().getPath();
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
                return headers;
            }

            @Override
            public Body body() {
                return Body.of(body);
            }

            @Override
            public Map<String, String> pathParams() {
                return Map.of();
            }

            @Override
            public Map<String, String> queryParams() {
                return Map.of();
            }
        };
    }
}
