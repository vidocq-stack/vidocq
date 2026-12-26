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
 * Jakarta Concurrency 3.1 on the Vidocq runtime, with Huygens: the brick and its Vauban engine
 * adapter come onto the application's module path through this extension, the adapter's build
 * compatible extension produces the default managed resources as CDI beans, and
 * {@link io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency.ConcurrencyNames} binds
 * their {@code java:comp/Default*} names for the naming extension (PLAN.md H5, decision D5).
 */
module io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency {
    requires transitive io.vidocq.runtime.spi;
    // The assembly: the brick, its spec API and its Vauban engine adapter reach the application.
    requires transitive io.vidocq.huygens.core;
    requires transitive jakarta.concurrency;
    requires io.vidocq.huygens.cdi.vauban;
    // The Transaction thread context provider (ServiceLoader-discovered): the spec-default
    // treatments clear the Transaction context, and this provider performs the suspend/resume.
    requires io.vidocq.huygens.transactions;
    requires io.vidocq.vauban.core;
    requires io.vidocq.vauban.naming;
    // The EE layer: @Resource injection on every bean instance (ServiceLoader-provided
    // InjectionContributor), resolved in this module graph so the contributor is installed.
    requires io.vidocq.vauban.ee;
    // The VaubanComponentProvider service type of the generated _VaubanComponents below.
    requires io.vidocq.vauban.api;
    requires jakarta.cdi;
    requires jakarta.inject;

    exports io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency.HuygensConcurrencyExtension;

    // ConcurrencyNames is created in-module by the generated provider: no opens to the container.
    provides io.vidocq.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency._VaubanComponents;
}
