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
package io.vidocq.champollion.protobuf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.champollion.protobuf.wkt.Any;
import io.vidocq.champollion.protobuf.wkt.Wrappers;

import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/**
 * An {@code Any} holding an {@code Any}, read from JSON, is encoded once, not copied at every level
 * (BUG-20261209-124).
 */
class AnyChainJsonTest {

    private static final String ANY_URL = "type.googleapis.com/google.protobuf.Any";
    private static final String BYTES_URL = "type.googleapis.com/google.protobuf.BytesValue";

    /** {@code anys} Any nested in one another, the innermost holding a {@code BytesValue} of {@code payload}. */
    private static String chain(int anys, byte[] payload) {
        String open = "{\"@type\":\"" + ANY_URL + "\",\"value\":";
        String inner = "{\"@type\":\"" + BYTES_URL + "\",\"value\":\""
                + Base64.getEncoder().encodeToString(payload) + "\"}";
        return open.repeat(anys - 1) + inner + "}".repeat(anys - 1);
    }

    /** The same chain built message by message, as the binary encoder writes it. */
    private static Any expected(int anys, byte[] payload) {
        Any any = new Any(BYTES_URL, Protobuf.toByteArray(new Wrappers.BytesValue(payload)));
        for (int i = 1; i < anys; i++) any = new Any(ANY_URL, Protobuf.toByteArray(any));
        return any;
    }

    @Test
    void a_chain_at_the_limit_reads_as_the_binary_encoder_writes_it() {
        byte[] payload = {1, 2, 3};
        for (int anys : new int[] {1, 2, 5, CodedInputStream.DEFAULT_RECURSION_LIMIT + 1}) {
            Any read = ProtobufJson.fromJson(Any.class, chain(anys, payload));
            Any expected = expected(anys, payload);
            assertEquals(expected.type_url(), read.type_url());
            assertArrayEquals(expected.value(), read.value(), "chain of " + anys);
            assertEquals(chain(anys, payload), ProtobufJson.toJson(read));
        }
    }

    @Test
    void empty_anys_in_a_chain_read_as_the_binary_encoder_writes_them() {
        String json = "{\"@type\":\"" + ANY_URL + "\",\"value\":{\"@type\":\"" + ANY_URL + "\",\"value\":{}}}";
        Any expected = new Any(ANY_URL, Protobuf.toByteArray(new Any(ANY_URL, Protobuf.toByteArray(
                new Any("", new byte[0])))));
        Any read = ProtobufJson.fromJson(Any.class, json);
        assertArrayEquals(expected.value(), read.value());

        String opaque = "{\"@type\":\"" + ANY_URL + "\",\"value\":{\"@type\":\"type.googleapis.com/x.Unknown\","
                + "\"value\":\"AQI=\"}}";
        Any wrapped = ProtobufJson.fromJson(Any.class, opaque);
        assertArrayEquals(Protobuf.toByteArray(new Any("type.googleapis.com/x.Unknown", new byte[] {1, 2})),
                wrapped.value());
    }

    @Test
    void a_chain_past_the_limit_is_still_refused() {
        // The top Any is at level 0: limit + 1 of them reach the limit, as for the writer.
        String past = chain(CodedInputStream.DEFAULT_RECURSION_LIMIT + 2, new byte[] {1});
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, past));
    }

    @Test
    void reading_a_chain_does_not_copy_the_payload_at_every_level() {
        byte[] payload = new byte[256 * 1024];
        Arrays.fill(payload, (byte) 3);
        String json = chain(CodedInputStream.DEFAULT_RECURSION_LIMIT, payload);
        for (int i = 0; i < 3; i++) ProtobufJson.fromJson(Any.class, json);
        long allocated = allocatedBy(() -> ProtobufJson.fromJson(Any.class, json));
        // Encoding each level again copied the payload a hundred times: about 31 MB here, 120 times the payload.
        // Read once, the text, the tree, the decoded payload and its encodings take about 21 times the payload.
        assertTrue(allocated < 32L * payload.length,
                "reading " + json.length() + " characters allocated " + allocated + " bytes");
    }

    /** Bytes the current thread allocates in {@code call}; reflection, as the module reads no management module. */
    private static long allocatedBy(Runnable call) {
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean").invoke(null);
            Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getCurrentThreadAllocatedBytes");
            long before = (Long) allocated.invoke(threads);
            call.run();
            return (Long) allocated.invoke(threads) - before;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }
}
