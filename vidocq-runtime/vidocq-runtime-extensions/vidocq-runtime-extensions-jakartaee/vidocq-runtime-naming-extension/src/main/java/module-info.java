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
 * The JNDI {@code java:} namespace, answered by the running CDI container through Vauban Naming, with the names
 * {@code vidocq.properties} declares. An application that declares names in code requires
 * {@code io.vidocq.jakartaee.vauban.naming} for {@code JndiBindings}.
 */
module io.vidocq.runtime.extensions.jakartaee.naming {
    requires transitive io.vidocq.jakartaee.vauban.naming;
    // @Resource injection into the beans of the application: the extension of vauban-resources turns the
    // @Resource sites into @Inject points whose names this namespace answers (Vidocq/vidocq#297).
    requires transitive io.vidocq.jakartaee.vauban.resources;
    requires io.vidocq.runtime.spi;
    // the generated _VaubanComponents implements VaubanComponentProvider (Vidocq/vidocq#1175)
    requires io.vidocq.jakartaee.vauban.api;
    // The pools answer java:comp/DefaultDataSource and java:comp/env/<name> (PoolNames).
    requires java.sql;
    // Optional: with transactions, a pool answers its name through Mansart's JtaDataSource (Enlisting).
    requires static io.vidocq.jakartaee.mansart.transactions.jdbc;
    requires static jakarta.transaction;
    // Optional: with Foy, the environment elements of web.xml and of the web fragments (DescriptorReader).
    requires static io.vidocq.jakartaee.foy.core;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.jakartaee.naming.NamingExtension;

    // ConfiguredNames is created in-module by the generated provider: no `opens` to the container.
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.extensions.jakartaee.naming._VaubanComponents;
}
