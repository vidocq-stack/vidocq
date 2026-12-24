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
 * APT processor that generates {@code @Named @Singleton} {@link javax.sql.DataSource} holders for an
 * application's named datasources at compile time (AOT-safe), from {@code @VidocqDataSources} and
 * {@code vidocq.pool.<name>.url} config keys. Emits plain Java sources through {@code Filer}.
 */
module io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen {
    requires java.compiler;
    // Only DefaultPoolBeanStandIn, which the processor of Vauban reads as a class file and nothing loads.
    requires static java.sql;
    requires static jakarta.inject;

    exports io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

    provides javax.annotation.processing.Processor
            with io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen.VidocqDataSourcesProcessor;
}
