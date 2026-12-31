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
package io.vidocq.jakartaee.mansart.data.tests;

import jakarta.data.Order;
import jakarta.data.Sort;
import jakarta.data.repository.BasicRepository;
import jakarta.data.repository.By;
import jakarta.data.repository.Find;
import jakarta.data.repository.Param;
import jakarta.data.repository.Query;
import jakarta.data.repository.Repository;

import java.util.List;

/**
 * Every way a repository method takes a value from its caller, for the test that proves a value never changes the
 * SQL that runs ({@code RequestValuesNeverChangeTheSqlTest}, Vidocq/vidocq#277).
 */
@Repository
public interface HostileInputMonikers extends BasicRepository<Moniker, Long> {

    /** A query derived from the method name. */
    List<Moniker> findByName(String name);

    /** A query derived from the method name, ordered by the caller. */
    List<Moniker> findByNameLike(String pattern, Order<Moniker> order);

    /** A {@code @Find} method. */
    @Find
    List<Moniker> named(@By("name") String name);

    /** A JDQL named parameter. */
    @Query("WHERE name = :name")
    List<Moniker> queried(@Param("name") String name);

    /** A JDQL positional parameter. */
    @Query("WHERE name = ?1")
    List<Moniker> positional(String name);

    /** A JDQL positional parameter, sorted by the caller. */
    @Query("WHERE name LIKE ?1")
    List<Moniker> sorted(String pattern, Sort<Moniker> sort);

    /** A JDQL positional parameter, ordered by the caller. */
    @Query("WHERE name LIKE ?1")
    List<Moniker> ordered(String pattern, Order<Moniker> order);
}
