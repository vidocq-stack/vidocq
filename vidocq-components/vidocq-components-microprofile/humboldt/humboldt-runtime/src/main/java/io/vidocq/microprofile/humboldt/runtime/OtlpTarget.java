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
package io.vidocq.microprofile.humboldt.runtime;

import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Where and how a signal exports over OTLP, as {@link HumboldtAutoConfigure} resolved it, with the keys it came from
 * so that an error names them.
 *
 * @param protocolKey the key of the protocol, signal-specific or general (set or not)
 * @param protocol    the protocol
 * @param endpointKey the key of the endpoint, signal-specific or general (set or not)
 * @param endpoint    the endpoint
 * @param headers     the headers ({@code OTEL_EXPORTER_OTLP_HEADERS})
 * @param timeout     the timeout of each export
 */
record OtlpTarget(String protocolKey, OtlpProtocol protocol, String endpointKey, String endpoint,
        List<Map.Entry<String, String>> headers, Duration timeout) {}
