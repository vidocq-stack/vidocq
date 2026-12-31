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

import jakarta.data.repository.BasicRepository;
import jakarta.data.repository.Delete;
import jakarta.data.repository.Insert;
import jakarta.data.repository.Repository;
import jakarta.data.repository.Save;
import jakarta.data.repository.Update;

import java.util.List;

/** Lifecycle methods taking several entities, as a list or an array (MANSART-016). */
@Repository
public interface ArticleBatchRepository extends BasicRepository<Article, Long> {

    @Insert
    List<Article> createAll(List<Article> articles);

    @Insert
    Article[] createArray(Article[] articles);

    @Insert
    void createQuietly(List<Article> articles);

    @Update
    List<Article> modifyAll(List<Article> articles);

    @Save
    List<Article> storeAll(List<Article> articles);

    @Delete
    void removeAll(List<Article> articles);
}
