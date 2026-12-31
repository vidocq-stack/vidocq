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
package io.vidocq.jakartaee.vauban.resources;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.spi.InjectionPoint;
import java.lang.annotation.Annotation;
import javax.naming.InitialContext;
import javax.naming.NamingException;

/**
 * The creator of the synthetic beans that answer a {@code @Resource} injection point: it reads the
 * {@link ResourceName} of the current injection point and looks that {@code java:} name up in the running
 * container, through the default {@link InitialContext} — the same resolution a direct JNDI lookup of the
 * application gets, links and providers included. When the name nothing binds, the
 * {@link ResourceUnbound unbound policy} decides: fail, or inject {@code null}.
 *
 * <p>One creator serves every name and every type: the bean is registered per required type, qualified by
 * {@link ResourceName} whose value is {@code @Nonbinding}, and the name comes from the injection point, as
 * MicroProfile Config does with {@code @ConfigProperties}.
 */
public final class ResourceSyntheticCreator implements SyntheticBeanCreator<Object> {

    @Override
    @SuppressWarnings("BanJNDI") // Vidocq's own java: naming, which deserializes nothing
    public Object create(Instance<Object> lookup, Parameters params) {
        InjectionPoint injectionPoint = lookup.select(InjectionPoint.class).get();
        String name = null;
        for (Annotation qualifier : injectionPoint.getQualifiers()) {
            if (qualifier instanceof ResourceName resourceName) {
                name = resourceName.value();
                break;
            }
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalStateException(
                    "No @ResourceName on " + injectionPoint + ": this bean answers a @Resource site only");
        }
        try {
            return new InitialContext().lookup(name);
        } catch (NamingException failure) {
            if (ResourceUnbound.policy() == ResourceUnbound.Policy.NULL) {
                return null;
            }
            throw new IllegalStateException("Cannot look up " + name + " for " + injectionPoint, failure);
        }
    }
}
