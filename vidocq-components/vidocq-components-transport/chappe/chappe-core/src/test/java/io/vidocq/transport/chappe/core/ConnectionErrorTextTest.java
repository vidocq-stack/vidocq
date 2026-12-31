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
package io.vidocq.transport.chappe.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.Test;

/** The text of a connection's I/O error in the log: a failed TLS handshake carries what the client sent. */
class ConnectionErrorTextTest {

    @Test
    void controlCharactersOfTheMessageAreEscaped() {
        var failure =
                new IOException("Illegal server name, name=x\r\n2026-12-18 INFO forged line" + (char) 0x1b + "[2J");

        String text = ChappeServer.connectionErrorText(failure);

        assertEquals(
                "I/O error on connection, closing: Illegal server name, name=x\\r\\n2026-12-18 INFO forged line\\x1b[2J",
                text);
    }

    @Test
    void aLongMessageIsCut() {
        String text = ChappeServer.connectionErrorText(new IOException("a".repeat(10_000)));

        assertTrue(text.length() < 400, "length " + text.length());
        assertTrue(text.endsWith("..."), text);
    }

    @Test
    void aMissingMessageIsNamedNull() {
        assertFalse(ChappeServer.connectionErrorText(new IOException()).contains("\n"));
        assertTrue(ChappeServer.connectionErrorText(new IOException()).endsWith("null"));
    }
}
