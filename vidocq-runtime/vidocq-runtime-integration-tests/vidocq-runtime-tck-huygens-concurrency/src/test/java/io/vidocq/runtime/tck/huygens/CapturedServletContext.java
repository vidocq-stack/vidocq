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
package io.vidocq.runtime.tck.huygens;

import io.vidocq.runtime.extensions.jakartaee.web.foy.spi.ServletDeploymentListener;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.servlet.ServletContext;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures the {@link ServletContext} of each deployment, so {@link HuygensDeploymentServlets}
 * can publish the per-servlet protocol metadata Arquillian's URL resource provider needs.
 * Found by the servlet extension's service loader.
 */
public final class CapturedServletContext implements ServletDeploymentListener {

    private static final AtomicReference<ServletContext> LAST = new AtomicReference<>();

    /** Created by the runtime's service loader. */
    public CapturedServletContext() {
        // Stateless.
    }

    @Override
    public void deployed(ServletContext context, BeanManager beanManager) {
        LAST.set(context);
    }

    static ServletContext last() {
        return LAST.get();
    }
}
