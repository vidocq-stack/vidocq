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

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.fuzz.FragmentedChannel;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Request heads read one after the other from one connection, with the parser and the request reused as a connection
 * reuses them. The first byte of the input is the size of the reads. The parser may only refuse with
 * {@link ParseException}, or report that the peer went away.
 */
class HttpRequestParserFuzzTest {

    @FuzzTest(maxDuration = "1m")
    void parseHeads(byte[] input) throws IOException {
        if (input.length == 0) {
            return;
        }
        var bytes = Arrays.copyOfRange(input, 1, input.length);
        assertEquals(
                transcript(bytes, Integer.MAX_VALUE),
                transcript(bytes, FragmentedChannel.chunkSize(input[0])),
                "the size of the reads changes what is read");
    }

    private static List<String> transcript(byte[] bytes, int chunk) throws IOException {
        var channel = new FragmentedChannel(bytes, chunk);
        var buffer = ByteBuffer.allocate(16 * 1024).flip();
        var parser = new HttpRequestParser();
        var request = new HttpRequestImpl();
        var heads = new ArrayList<String>();
        try {
            while (parser.parse(buffer, channel, request, ServerConfig.DEFAULT) == ParseResult.COMPLETE) {
                var head = new StringBuilder(request.method() + " " + request.rawUri + " " + request.version());
                request.headers()
                        .forEach(h ->
                                head.append('|').append(h.name()).append(':').append(h.value()));
                heads.add(head.toString());
                parser.reset();
                request.reset();
            }
            heads.add("closed");
        } catch (ParseException e) {
            heads.add("refused " + e.statusCode().code());
        } catch (EOFException _) {
            heads.add("eof");
        }
        return heads;
    }
}
