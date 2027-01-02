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

import java.util.Objects;
import java.util.concurrent.Executor;

import io.vidocq.transport.chappe.api.OpenFiles;

/**
 * What a server shares with each of its HTTP/2 connections: the ledger of the handlers its ended connections left
 * running (BUG-20261204-02), and the executor that runs the handler of each stream, so that stopping the server
 * interrupts them and waits for them (BUG-20261209-113), and the count of the files the server holds open at once
 * (BUG-20270102-06). Not an API: exported to {@code io.vidocq.transport.chappe.core} alone.
 *
 * @param orphanedHandlers the handlers left running by the server's ended connections, by peer
 * @param streamExecutor   runs the handler of each stream, one task per stream, each on a thread of its own; a task
 *                         it rejects is a stream refused
 * @param openFiles        the files the server holds open at once to send them, for every connection of the server
 */
public record Http2ServerResources(OrphanedHandlers orphanedHandlers, Executor streamExecutor, OpenFiles openFiles) {

    /** Checks that none is {@code null}. */
    public Http2ServerResources {
        Objects.requireNonNull(orphanedHandlers, "orphanedHandlers");
        Objects.requireNonNull(streamExecutor, "streamExecutor");
        Objects.requireNonNull(openFiles, "openFiles");
    }

    /** The resources of a server that counts no open file. */
    public Http2ServerResources(OrphanedHandlers orphanedHandlers, Executor streamExecutor) {
        this(orphanedHandlers, streamExecutor, OpenFiles.unlimited());
    }
}
