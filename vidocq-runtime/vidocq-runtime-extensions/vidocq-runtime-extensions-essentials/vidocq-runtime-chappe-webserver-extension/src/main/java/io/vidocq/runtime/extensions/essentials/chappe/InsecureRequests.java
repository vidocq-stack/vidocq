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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.Locale;

/**
 * {@value #KEY}: what the {@value ChappeListener#DEFAULT} listener does with a request over plain HTTP when the
 * application also listens over HTTPS.
 */
enum InsecureRequests {

    /** Plain HTTP is served like HTTPS: the default. */
    ENABLED,
    /** Every plain request is answered with a 308 to the same URL on the HTTPS listener. */
    REDIRECT,
    /** No plain HTTP listener: the mounts of the default listener are served over HTTPS only. */
    DISABLED;

    static final String KEY = "vidocq.http.insecure-requests";

    /**
     * Reads {@value #KEY}.
     *
     * @throws IllegalArgumentException when the value is none of {@code enabled}, {@code redirect}, {@code disabled}
     */
    static InsecureRequests from(VidocqConfig config) {
        String raw = config.getValue(KEY, String.class).map(String::trim).filter(v -> !v.isEmpty()).orElse("enabled");
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "enabled" -> ENABLED;
            case "redirect" -> REDIRECT;
            case "disabled" -> DISABLED;
            default -> throw new IllegalArgumentException(KEY + " is one of enabled, redirect, disabled, got '" + raw
                    + "'");
        };
    }
}
