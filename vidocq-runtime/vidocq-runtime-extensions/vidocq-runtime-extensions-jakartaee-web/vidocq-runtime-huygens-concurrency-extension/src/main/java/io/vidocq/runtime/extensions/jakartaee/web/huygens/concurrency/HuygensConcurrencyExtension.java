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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import io.vidocq.runtime.spi.VidocqExtension;

/**
 * Jakarta Concurrency 3.1 on Vidocq, with Huygens (PLAN.md H5, decision D5).
 *
 * <p>This extension is the assembly: depending on it puts {@code huygens-core} and
 * {@code huygens-cdi-vauban} on the application's path, and Vauban picks the adapter's build
 * compatible extension up through the standard CDI 4.1 ServiceLoader contract — the same way
 * Mansart Transactions' extension lets Vauban find {@code mansart-transactions-cdi}. The default
 * managed resources ({@code ManagedExecutorService}, {@code ManagedScheduledExecutorService},
 * {@code ContextService}, {@code ManagedThreadFactory}) become injectable CDI beans, and
 * {@link ConcurrencyNames} binds their {@code java:comp/Default*} names, answered when the
 * application also has the naming extension.
 *
 * <p>No lifecycle glue yet: the brick needs no configuration key and no boot-time check, so the
 * extension only carries its name. STAGING: Huygens still lives in vidocq-incubator, so this
 * module is not published until the brick moves to vidocq-preview.
 */
public final class HuygensConcurrencyExtension implements VidocqExtension {

    @Override
    public String name() {
        return "concurrency-huygens";
    }
}
