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
package io.vidocq.chappe.http.internal;

import java.util.Locale;
import java.util.Set;

/**
 * The fields, lower-cased, that frame the message, route it or control the connection: their value is needed
 * before the content, so only the header section may carry them (RFC 9110 §6.5.1). Sent as trailers they are
 * read, counted against the bounds of the header section, and dropped, never delivered: nothing can merge them
 * into the headers. Both trailer paths drop them here — the HTTP/1.1 chunked one ({@code ChunkedInputStream},
 * BUG-20261205-85) and the HTTP/2 one ({@code Http2Connection}, BUG-20261206-01).
 */
public final class HeaderSectionOnly {

    private static final Set<String> FIELDS = Set.of(
            "content-length",
            "transfer-encoding",
            "host",
            "connection",
            "keep-alive",
            "proxy-connection",
            "te",
            "trailer",
            "upgrade");

    private HeaderSectionOnly() {}

    /** Whether {@code name} is one of the fields only the header section may carry, whatever its case. */
    public static boolean contains(String name) {
        return name != null && FIELDS.contains(name.toLowerCase(Locale.ROOT));
    }
}
