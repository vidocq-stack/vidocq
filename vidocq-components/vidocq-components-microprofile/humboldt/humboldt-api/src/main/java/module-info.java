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
/**
 * Humboldt — MicroProfile Telemetry 2.2 implementation.
 *
 * <p>API module: stable public surface. Exports the {@code Humboldt} facade
 * and the SPI interfaces consumed by the SDK modules (trace, metric, log)
 * and by Vidocq extensions (chappe, cassini, vauban).</p>
 */
module io.vidocq.microprofile.humboldt.api {

    exports io.vidocq.microprofile.humboldt;
    exports io.vidocq.microprofile.humboldt.spi;

    uses io.vidocq.microprofile.humboldt.spi.SpanExporterProvider;
    uses io.vidocq.microprofile.humboldt.spi.MetricReaderProvider;
    uses io.vidocq.microprofile.humboldt.spi.LogRecordExporterProvider;
    uses io.vidocq.microprofile.humboldt.spi.SamplerProvider;
    uses io.vidocq.microprofile.humboldt.spi.ResourceProvider;
}
