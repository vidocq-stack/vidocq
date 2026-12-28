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
 * Vidocq extension that exposes a {@link io.vidocq.mansart.pool.core.MansartDataSource} as the
 * application's {@code @Default} JDBC {@link javax.sql.DataSource}, configured from
 * {@code vidocq.pool.*} properties.
 */
// The bean of the default pool, MansartPoolHolder, is added when the application starts (addHostBean): the build of an
// application cannot see it, so the module declares its type. Vauban's processor, which compiles this module, writes
// the marker an application on the class path finds, and an application on the module path reads this annotation.
@io.vidocq.vauban.api.HostBeans(javax.sql.DataSource.class)
module io.vidocq.runtime.extensions.jakartaee.web.mansart.pool {
    requires transitive io.vidocq.runtime.spi;
    requires io.vidocq.vauban.core;
    // Re-exported: the application reads the pool API (Vidocq/vidocq#1241).
    requires transitive io.vidocq.mansart.pool.api;
    requires io.vidocq.mansart.pool.core;
    requires jakarta.cdi;
    requires jakarta.inject;
    requires java.sql;        // javax.sql.DataSource

    // CDI scans MansartPoolHolder for @Produces; the package needs to be opened so the
    // generated bean factory can construct it.
    exports io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;
    opens   io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

    // What the pool panel of the -dev module reads (Vidocq/vidocq#143); no other module sees it.
    exports io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.live
            to io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.dev;

    // Connection decorators, a telemetry glue module's JDBC spans for one (BUG-20261030-25).
    uses io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.JdbcConnectionDecorator;

    // The pools another extension declares, such as the <data-source>s of web.xml.
    uses io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.PoolDeclarations;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.MansartPoolExtension;
}
