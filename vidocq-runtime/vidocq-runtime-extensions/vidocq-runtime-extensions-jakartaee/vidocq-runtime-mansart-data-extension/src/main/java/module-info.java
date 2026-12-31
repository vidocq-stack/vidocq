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
 * Vidocq extension that fails fast on boot if Mansart Data cannot reach its {@link
 * javax.sql.DataSource}, logs the {@code @Repository} interfaces wired by the underlying
 * {@code mansart-data-cdi} BCE, and writes their catalogue — entities, columns, repositories and methods — as the
 * {@code mansart-data} section of the startup report.
 *
 * <p>The actual repository discovery is done by Vauban's automatic scan of
 * {@code META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension}
 * — this extension does not register the BCE itself; it only validates wiring at boot.
 */
module io.vidocq.runtime.extensions.jakartaee.mansart.data {
    requires transitive io.vidocq.runtime.spi;
    requires io.vidocq.jakartaee.vauban.core;
    requires transitive io.vidocq.jakartaee.mansart.data.core;
    requires transitive io.vidocq.jakartaee.mansart.data.cdi;
    requires transitive jakarta.data;
    // The application's entities carry @Entity, @Id, @Column (BUG-20261030-09).
    requires transitive jakarta.persistence;
    requires jakarta.cdi;
    requires java.sql;        // javax.sql.DataSource

    // What the -dev module's panel reads, the catalogue and the repository interfaces; no other module sees it.
    exports io.vidocq.runtime.extensions.jakartaee.mansart.data.live
            to io.vidocq.runtime.extensions.jakartaee.mansart.data.dev;

    // The boot check asks the dialects whether one supports the database (BUG-20261030-10).
    uses io.vidocq.jakartaee.mansart.data.dialect.DialectFactory;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.jakartaee.mansart.data.MansartDataIntegrationExtension;
}
