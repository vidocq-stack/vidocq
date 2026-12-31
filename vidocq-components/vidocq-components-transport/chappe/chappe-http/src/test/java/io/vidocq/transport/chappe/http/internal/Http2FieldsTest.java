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
package io.vidocq.transport.chappe.http.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The HTTP/2 field syntax (RFC 9113 §8.2.1) the server and the gRPC client share. */
class Http2FieldsTest {

    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\rb", "a\nb", "\r\n", "a\u0001b", "a\u007fb", " lead", "trail ", "\tlead"})
    void aValueWithAControlOrOuterWhitespaceIsNotWellFormed(String value) {
        assertFalse(Http2Fields.isWellFormed("x-a", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "X-Upper", "x name", "x:colon", "x\u0000nul", "xé"})
    void aNameThatIsNotALowercaseTokenIsNotWellFormed(String name) {
        assertFalse(Http2Fields.isWellFormed(name, "v"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "v", "a b", "a\tb", "café", "!~"})
    void aValueOfVisibleCharactersObsTextAndInnerWhitespaceIsWellFormed(String value) {
        assertTrue(Http2Fields.isWellFormed("x-a", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {":status", ":path", "grpc-status", "x-1_a"})
    void aPseudoHeaderOrALowercaseTokenNameIsWellFormed(String name) {
        assertTrue(Http2Fields.isWellFormed(name, "200"));
    }
}
