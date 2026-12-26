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
 * The Security context provider of Jakarta Concurrency (PLAN.md H6): a
 * {@link jakarta.enterprise.concurrent.spi.ThreadContextProvider} of type
 * {@code "Security"} over Kerckhoffs' public {@code CallerContext} SPI — the
 * engine-adapter exception, like huygens-cdi-vauban on Vauban.
 *
 * <p>The kerckhoffs-api requires is deliberately not {@code static}: without the
 * SPI this module does not resolve, so its provider never enters a
 * {@link java.util.ServiceLoader} scan — a provider class that failed to load
 * would break the whole scan of every other provider.
 */
module io.vidocq.huygens.security {
    requires io.vidocq.kerckhoffs.api;
    requires jakarta.concurrency;

    provides jakarta.enterprise.concurrent.spi.ThreadContextProvider
            with io.vidocq.huygens.security.SecurityThreadContextProvider;
}
