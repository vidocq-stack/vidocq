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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.function.BiConsumer;

import io.vidocq.transport.chappe.http.internal.LingeringClose;

import org.junit.jupiter.api.Test;

/**
 * The TLS transport of this module sets how a lingering close goes over TLS, once. A second hook, a different one, was
 * dropped without a word: the first stayed, and whoever set the second believed it in place (BUG-20261211-14).
 */
class LingeringCloseTlsHookTest {

    @Test
    void theSameHookMayBeSetAgain() {
        assertDoesNotThrow(() -> LingeringClose.drainTlsWith(SslHandler.TLS_LINGER));
    }

    @Test
    void aDifferentHookIsRefused() {
        BiConsumer<ReadableByteChannel, ByteBuffer> other = (_, _) -> {};
        // SslHandler has set its hook when its class was initialised, which the first assertion of the class ensures.
        assertNotNull(SslHandler.TLS_LINGER);

        var refused = assertThrows(IllegalStateException.class, () -> LingeringClose.drainTlsWith(other));
        assertTrue(refused.getMessage().contains("TLS"), refused.getMessage());
    }
}
