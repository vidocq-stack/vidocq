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
 * Knock CDI integration for the Vauban container — automatic discovery of beans
 * annotated with {@code @Liveness}, {@code @Readiness}, and {@code @Startup}, with
 * registration in the {@code HealthCheckRegistry}.
 *
 * <p>A {@code HealthCheck} bean that carries none of the three probe qualifiers is not a
 * health-check procedure: it is an ordinary CDI bean, silently ignored (MicroProfile
 * Health 4.0 §4.2) — it is neither registered nor a deployment error.</p>
 *
 * <p>Optional module: a standalone SE deployment does not need this module and can feed
 * the registry directly through its programmatic API.</p>
 */
module io.vidocq.microprofile.knock.cdi.vauban {
    requires transitive io.vidocq.microprofile.knock.core;

    requires static jakarta.cdi;
    requires static jakarta.inject;
    requires static jakarta.annotation;
    // Required at runtime under any CDI container, not only Vauban: the build weaves a
    // `(io.vidocq.jakartaee.vauban.api.ProxyLink)` entry constructor into the normal-scoped beans, so their
    // classes cannot be loaded without this module. It also supplies the VaubanComponentProvider
    // service type.
    requires io.vidocq.jakartaee.vauban.api;

    // In-module instantiation AND method invocation of this package's beans
    // (HealthCheckRegistrar, KnockCdiHealthCheckRegistry), generated as _VaubanComponents co-located
    // in io.vidocq.microprofile.knock.cdi.internal: the container creates them through their package-private
    // @Inject constructors and fires the @Observes @Initialized observer through this provider — so
    // it needs no deep reflection and no `opens … to io.vidocq.jakartaee.vauban.core`.
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider
            with io.vidocq.microprofile.knock.cdi.internal._VaubanComponents;
}