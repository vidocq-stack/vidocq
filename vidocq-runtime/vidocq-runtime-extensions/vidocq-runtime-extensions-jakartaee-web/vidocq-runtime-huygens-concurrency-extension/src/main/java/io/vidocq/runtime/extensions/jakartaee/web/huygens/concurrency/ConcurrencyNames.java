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

import io.vidocq.vauban.naming.Binder;
import io.vidocq.vauban.naming.JndiBindings;
import io.vidocq.vauban.naming.JndiTarget;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import java.lang.annotation.Annotation;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The default managed resources under their Jakarta EE platform names
 * ({@code java:comp/DefaultManagedExecutorService}, {@code java:comp/DefaultManagedScheduledExecutorService},
 * {@code java:comp/DefaultManagedThreadFactory}, {@code java:comp/DefaultContextService}), bound to the
 * beans the Huygens build compatible extension produces.
 *
 * <p>A name is bound only when the container has a bean of its type, so an application without the
 * Huygens beans declares nothing that fails its start. The names are answered only when the
 * application has the naming extension, which asks this bean for them; otherwise nothing looks
 * them up. {@code @Dependent}: the naming service destroys it once it has bound the names.
 */
@Dependent
public class ConcurrencyNames implements JndiBindings {

    /** The platform names, to the type of the bean each one is bound to. */
    static final Map<String, Class<?>> DEFAULT_NAMES = Map.of(
            "java:comp/DefaultManagedExecutorService", ManagedExecutorService.class,
            "java:comp/DefaultManagedScheduledExecutorService", ManagedScheduledExecutorService.class,
            "java:comp/DefaultManagedThreadFactory", ManagedThreadFactory.class,
            "java:comp/DefaultContextService", ContextService.class);

    private final Predicate<JndiTarget.Bean> resolvable;

    /**
     * The default names, bound when the container has a bean of their type.
     *
     * @param beanManager the running container
     */
    @Inject
    public ConcurrencyNames(BeanManager beanManager) {
        this(bean -> !beanManager.getBeans(bean.type(), bean.qualifiers().toArray(Annotation[]::new)).isEmpty());
    }

    ConcurrencyNames(Predicate<JndiTarget.Bean> resolvable) {
        this.resolvable = resolvable;
    }

    @Override
    public void bind(Binder binder) {
        DEFAULT_NAMES.forEach((name, type) -> {
            var target = new JndiTarget.Bean(type, Set.of(),
                    type.getName() + " of the Jakarta Concurrency default resources");
            if (resolvable.test(target)) {
                binder.bind(name, target);
            }
        });
    }
}
