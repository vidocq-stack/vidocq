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
package io.vidocq.transport.chappe.websocket.internal;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.StatusCode;

/**
 * What a {@code WebSocketClient} was built with.
 *
 * @param sslContext the TLS context of a {@code wss} URI, {@code null} for the JVM's default one
 */
public record ClientSettings(
        URI uri,
        Headers headers,
        List<String> subprotocols,
        SSLContext sslContext,
        Duration connectTimeout,
        Duration handshakeTimeout,
        UnaryOperator<Headers> onRequest,
        BiConsumer<StatusCode, Headers> onResponse) {}
