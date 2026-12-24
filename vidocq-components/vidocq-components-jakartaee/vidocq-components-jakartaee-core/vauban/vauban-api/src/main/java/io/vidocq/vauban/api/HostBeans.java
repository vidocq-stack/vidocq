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
package io.vidocq.vauban.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The types of the beans a Java module adds to the container when the application starts, which the build cannot see:
 * a bean the embedding runtime adds with {@code VaubanContainerBuilder.addHostBean(type, factory)}, such as the holder
 * of a connection pool that exists only when it is configured.
 *
 * <p>Vauban's annotation processor checks every injection point of an application when it compiles it, and refuses
 * the build when no bean of the required type is in sight. A bean added at start is not in sight, so a plain
 * {@code @Inject DataSource} failed the build while {@code Instance<DataSource>}, which the build does not check,
 * worked. The module that adds the bean declares its type on its module declaration:
 *
 * {@snippet lang = java:
 * @HostBeans(DataSource.class)
 * module com.acme.pool {
 *     requires io.vidocq.vauban.api;
 *     requires java.sql;
 * }
 * }
 *
 * <p>The processor reads the annotation from the module declarations it can observe: the modules of the module graph
 * of the compilation, so an application that {@code requires} the module, directly or not. Nothing is added to the
 * annotation processor path, and no class is loaded or run. A module on the class path has no module declaration
 * to read: its host beans are not seen, and the application injects them with {@code Instance<T>}.
 *
 * <p>Each listed type is the type of one bean with the qualifiers {@code @Default} and {@code @Any} and no scope
 * proxy. The processor counts it only when no other bean has that type with {@code @Default}: an application that
 * declares its own bean of the type is checked against that bean, as before. The bean exists at start when the
 * module adds it; the container checks the injection points again then, and refuses the deployment if it does not.
 * A listed type is a class or an interface that is not generic: a parameterised type is not matched.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.MODULE)
public @interface HostBeans {

    /** The types of the beans the module adds when the application starts. */
    Class<?>[] value();
}
