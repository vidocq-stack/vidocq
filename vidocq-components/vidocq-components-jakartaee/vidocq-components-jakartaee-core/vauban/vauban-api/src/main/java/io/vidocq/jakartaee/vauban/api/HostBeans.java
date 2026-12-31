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
package io.vidocq.jakartaee.vauban.api;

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
 *     requires io.vidocq.jakartaee.vauban.api;
 *     requires java.sql;
 * }
 * }
 *
 * <p>The processor finds the declaration in two ways, so the application changes nothing and adds no line to its
 * build, whether it runs on the module path or on the class path:
 * <ul>
 *   <li>on the module path, it reads the annotation from the module declarations it can observe, the modules of the
 *       module graph of the compilation, jars included;</li>
 *   <li>on the class path, a jar has no module declaration to read, and a resource is not enumerable. The compilation
 *       of the module that carries the annotation, when it runs Vauban's processor, writes a marker for each listed
 *       top-level type: an empty interface {@code io.vidocq.jakartaee.vauban.hostbeans.<type>}, so {@code javax.sql.DataSource}
 *       is declared by {@code io.vidocq.jakartaee.vauban.hostbeans.javax.sql.DataSource}. The processor looks a marker up by
 *       that name, in any entry of the class path, for the types an injection point needs and no bean provides. A
 *       marker is never loaded, and its package is named after the type, so two modules share one only when both add
 *       a bean of the same type.</li>
 * </ul>
 * The annotation may also be written on a class, for a module that has no module declaration.
 *
 * <p>Each listed type is the type of one bean with the qualifiers {@code @Default} and {@code @Any} and no scope
 * proxy. The processor counts it only when no other bean has that type with {@code @Default}: an application that
 * declares its own bean of the type is checked against that bean, as before. The bean exists at start when the
 * module adds it; the container checks the injection points again then, and refuses the deployment if it does not.
 * A listed type is a top-level class or interface that is not generic: a parameterised type is not matched, and a
 * member type is read on the module path only.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.MODULE, ElementType.TYPE})
public @interface HostBeans {

    /** The types of the beans the module adds when the application starts. */
    Class<?>[] value();
}
