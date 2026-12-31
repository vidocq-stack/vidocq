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
package io.vidocq.jakartaee.noether.jpa.core.spi;

/**
 * The most connections the pool of a unit hands out at once. A container that gives a unit its {@code DataSource} and
 * knows the size of the pool behind it passes this object as {@link #PROPERTY}: Noether refuses a unit with a
 * {@code TABLE} identifier generator on a pool of one connection when the factory is created, where the first
 * {@code persist} would otherwise wait for a connection it cannot get (BUG-20261204-64). It is the limit of the
 * transactions and of the allocation of identifiers together: not for a JTA unit that allocates on another pool.
 *
 * @param maxSize the most connections at once
 * @param setting the setting that gives the size, which the error names
 */
public record ConnectionLimit(int maxSize, String setting) {

    /** The property of the factory that carries the limit. */
    public static final String PROPERTY = "io.vidocq.noether.jpa.connection-limit";
}
