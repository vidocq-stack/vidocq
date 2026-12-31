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
package io.vidocq.transport.chappe.grpc.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The first message of a gRPC-Web response: absent when the server sent none, which an empty message is not. */
class GrpcWebResponseTest {

    @Test
    void aResponseWithoutMessageHasNoFirstMessage() {
        var response = new GrpcWebResponse(List.of(), 5, "not found", Map.of());

        assertTrue(response.firstMessage().isEmpty());
    }

    @Test
    void anEmptyMessageIsStillAMessage() {
        var response = new GrpcWebResponse(List.of(new byte[0]), 0, null, Map.of());

        assertArrayEquals(new byte[0], response.firstMessage().orElseThrow());
    }

    @Test
    void theFirstOfTheMessagesIsTheFirstMessage() {
        var response = new GrpcWebResponse(List.of(new byte[] {1}, new byte[] {2}), 0, null, Map.of());

        assertArrayEquals(new byte[] {1}, response.firstMessage().orElseThrow());
    }
}
