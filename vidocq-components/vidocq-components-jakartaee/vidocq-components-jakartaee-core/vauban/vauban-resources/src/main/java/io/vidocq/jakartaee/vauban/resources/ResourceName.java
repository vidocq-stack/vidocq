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

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import jakarta.enterprise.util.Nonbinding;
import jakarta.inject.Qualifier;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * The {@code java:} name a {@code @Resource} injection point looks its resource up under, carried as a qualifier:
 * the build compatible extension adds it next to the {@code @Inject} it adds on the annotated field or setter.
 *
 * <p>{@link #value()} is {@code @Nonbinding}: one synthetic bean per required type answers every name, and the
 * creator reads the name of the current injection point, as MicroProfile Config does with
 * {@code @ConfigProperties.prefix}.
 */
@Qualifier
@Retention(RUNTIME)
@Target({TYPE, FIELD, METHOD, PARAMETER})
public @interface ResourceName {

    /**
     * The absolute {@code java:} name of the resource, computed from the {@code @Resource} annotation after the
     * rules of the Jakarta EE platform: {@code lookup()} as it is, else {@code name()} in {@code java:comp/env},
     * else {@code mappedName()} as it is, else the derived default name.
     *
     * @return the name; empty only on the qualifier of the synthetic beans, where it is ignored
     */
    @Nonbinding String value() default "";
}
