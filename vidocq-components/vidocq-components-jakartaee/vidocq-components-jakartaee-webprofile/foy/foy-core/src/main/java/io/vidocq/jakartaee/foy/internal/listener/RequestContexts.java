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
package io.vidocq.jakartaee.foy.internal.listener;

import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The CDI request contexts Foy starts, through the standard {@link RequestContextController}: one for each servlet
 * request ({@link CdiRequestScopeListener}), one for each call into the application outside a request ({@link #run}).
 */
public final class RequestContexts {

    private static final System.Logger LOG = System.getLogger(RequestContexts.class.getName());

    private final BeanManager beanManager;
    private final AtomicReference<Bean<?>> controllerBean = new AtomicReference<>();

    public RequestContexts(BeanManager beanManager) {
        this.beanManager = Objects.requireNonNull(beanManager, "beanManager");
    }

    /**
     * A controller for one context: the bean is {@code @Dependent}, and what {@code activate()} opened only the
     * same instance closes. The bean itself is resolved by the first call that can: typesafe resolution on every
     * request took close to half of the Java CPU samples of a small servlet.
     *
     * @return {@code null} when the container has no such bean
     */
    RequestContextController newController() {
        Bean<?> bean = controllerBean.get();
        if (bean == null) {
            var beans = beanManager.getBeans(RequestContextController.class);
            if (beans.isEmpty()) {
                return null;
            }
            // Two first requests may both resolve it: they get the same bean.
            bean = beanManager.resolve(beans);
            controllerBean.set(bean);
        }
        return (RequestContextController) beanManager.getReference(bean, RequestContextController.class,
                beanManager.createCreationalContext(bean));
    }

    /**
     * Runs {@code callback} in a request context of its own; in the one of this thread when it is active already, and
     * without any when the container cannot start one. What {@code callback} throws propagates, once the context
     * ended.
     */
    public void run(Runnable callback) {
        RequestContextController started = start();
        try {
            callback.run();
        } finally {
            if (started != null) {
                end(started);
            }
        }
    }

    /** The controller of the context this started, {@code null} when it started none. */
    private RequestContextController start() {
        try {
            RequestContextController controller = newController();
            return controller != null && controller.activate() ? controller : null;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "No CDI request context for this call", e);
            return null;
        }
    }

    /** A failure here must not hide what the callback threw. */
    private static void end(RequestContextController controller) {
        try {
            controller.deactivate();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "The CDI request context of a call did not end cleanly", e);
        }
    }
}
