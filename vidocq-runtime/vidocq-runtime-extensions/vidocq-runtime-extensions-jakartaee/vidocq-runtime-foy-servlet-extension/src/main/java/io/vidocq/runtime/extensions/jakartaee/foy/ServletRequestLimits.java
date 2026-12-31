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
package io.vidocq.runtime.extensions.jakartaee.foy;

import io.vidocq.jakartaee.foy.chappe.FoyChappeBoot;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Foy's container request limits and its live session limit, read from {@code vidocq.servlet.max-*}: a key left
 * unset keeps Foy's default. A value that is not a number, or that Foy refuses, stops the start with the key in the
 * message.
 */
final class ServletRequestLimits {

    static final String MAX_PARAMETER_COUNT = "vidocq.servlet.max-parameter-count";
    static final String MAX_FORM_BODY_SIZE = "vidocq.servlet.max-form-body-size";
    static final String MAX_CHUNKED_REQUEST_BODY_SIZE = "vidocq.servlet.max-chunked-request-body-size";
    static final String MAX_MULTIPART_PARTS = "vidocq.servlet.max-multipart-parts";
    static final String MAX_MULTIPART_PART_HEADER_SIZE = "vidocq.servlet.max-multipart-part-header-size";
    static final String MAX_MULTIPART_PART_HEADERS = "vidocq.servlet.max-multipart-part-headers";
    static final String MAX_ACTIVE_SESSIONS = "vidocq.servlet.max-active-sessions";
    static final String MAX_SESSIONS_PER_PRINCIPAL = "vidocq.servlet.max-sessions-per-principal";

    private ServletRequestLimits() {}

    /** Hands the configured limits to {@code builder}. */
    static void applyTo(VidocqConfig config, FoyChappeBoot.Builder builder) {
        apply(config, MAX_PARAMETER_COUNT, Integer::parseInt, builder::maxParameterCount);
        apply(config, MAX_FORM_BODY_SIZE, Long::parseLong, builder::maxFormBodySize);
        apply(config, MAX_CHUNKED_REQUEST_BODY_SIZE, Long::parseLong, builder::maxChunkedRequestBodySize);
        apply(config, MAX_MULTIPART_PARTS, Integer::parseInt, builder::maxMultipartParts);
        apply(config, MAX_MULTIPART_PART_HEADER_SIZE, Integer::parseInt, builder::maxMultipartPartHeaderSize);
        apply(config, MAX_MULTIPART_PART_HEADERS, Integer::parseInt, builder::maxMultipartPartHeaders);
        apply(config, MAX_ACTIVE_SESSIONS, Integer::parseInt, builder::maxActiveSessions);
        apply(config, MAX_SESSIONS_PER_PRINCIPAL, Integer::parseInt, builder::maxSessionsPerPrincipal);
    }

    private static <T> void apply(VidocqConfig config, String key, Function<String, T> parser, Consumer<T> setter) {
        String value = config.getValue(key).orElse(null);
        if (value == null) return;
        T parsed;
        try {
            parsed = parser.apply(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a number, got '" + value + "'", e);
        }
        try {
            setter.accept(parsed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(key + ": " + e.getMessage(), e);
        }
    }
}
