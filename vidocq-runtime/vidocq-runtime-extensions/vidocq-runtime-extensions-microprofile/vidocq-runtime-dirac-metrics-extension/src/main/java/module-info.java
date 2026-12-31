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
 * <h2>Vidocq Runtime :: Dirac metrics extension</h2>
 *
 * <p><em>wrapper</em> module that activates Dirac (MicroProfile Metrics 5.1) in a vidocq
 * deployment — same strategy as {@code vidocq-runtime-knock-health-extension} (see ADR-002 in
 * the {@code knock} repo). Its one class, {@code DiracMetricsExtension}, reads the registries
 * for the {@code metrics} section of the startup report; it takes no part in the integration
 * itself. The live panel of the dev console lives in the companion module
 * {@code vidocq-runtime-dirac-metrics-extension-dev} (Vidocq/vidocq#143), which only
 * {@code vidocq:dev} adds.</p>
 *
 * <p>The integration is 100% based on standard SPIs:</p>
 * <ul>
 *   <li>CDI 4.1 BuildCompatibleExtension of {@code io.vidocq.microprofile.dirac.cdi.vauban}
 *       — discover {@code @Counted/@Timed/@Gauge} and produce the
 *       {@code @ApplicationScoped MetricRegistry} beans (APPLICATION/BASE/VENDOR);</li>
 *   <li>JAX-RS scanning of {@code @Path} beans by
 *       {@code vidocq-runtime-cassini-rest-extension} — automatic mount of
 *       {@code MetricsResource} (@Path("/metrics")).</li>
 * </ul>
 *
 * <p>Exposed endpoint (prefixed by the configured mount): {@code /metrics} (OpenMetrics
 * text by default, JSON on {@code Accept: application/json}).</p>
 */
module io.vidocq.runtime.extensions.microprofile.dirac {
    // The MicroProfile Config API, which this extension reads its keys through and an application's
    // @Inject @ConfigProperty needs. The implementation is the application's own extension, config-ravel by
    // default (Vidocq/vidocq#925).
    requires transitive org.eclipse.microprofile.config;

    // Dirac modules — transitively re-exposed so consuming apps can use @Counted/@Timed/@Gauge
    // and inject MetricRegistry without manually declaring requires on Dirac.
    requires transitive io.vidocq.microprofile.dirac.api;
    requires transitive io.vidocq.microprofile.dirac.core;
    requires transitive io.vidocq.microprofile.dirac.cdi.vauban;
    requires transitive io.vidocq.microprofile.dirac.rest;

    // Cassini REST extension: it scans the dirac JAX-RS resource (@Path("/metrics")).
    requires io.vidocq.runtime.extensions.jakartaee.cassini;

    requires jakarta.cdi;
    requires jakarta.ws.rs;

    // DiracMetricsExtension: the metrics section of the startup report. The devconsole SPI no longer
    // brings io.vidocq.runtime.spi transitively (Vidocq/vidocq#143), so it is required directly.
    requires transitive io.vidocq.runtime.spi;

    // What the metrics panel of the -dev module reads (Vidocq/vidocq#143); no other module sees it.
    exports io.vidocq.runtime.extensions.microprofile.dirac.live to io.vidocq.runtime.extensions.microprofile.dirac.dev;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.microprofile.dirac.DiracMetricsExtension;
}
