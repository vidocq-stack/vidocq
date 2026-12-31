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
import jakarta.data.repository.Repository;
import jakarta.transaction.Transactional;

import java.util.List;

/**
 * Test fixture for verifying {@code @Transactional} propagation by {@code RepositoryWriter}.
 *
 * <p>The class-level {@code @Transactional} must be reproduced on the generated
 * {@code TransactionalArticleRepositoryImpl}, and the method-level {@code @Transactional(REQUIRES_NEW)}
 * on {@code findByTitleSensitive} must also appear on the generated override.
 */
@Repository
@Transactional
public interface TransactionalArticleRepository extends BasicRepository<Article, Long> {

    long count();

    List<Article> findByTitle(String title);

    /**
     * Method with a more specific transaction annotation — must be emitted verbatim on the
     * generated override even when the class already carries a broader {@code @Transactional}.
     * Per CDI interceptor binding rules the method-level annotation overrides the class level.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    List<Article> findByTitleSensitive(String title);
}
