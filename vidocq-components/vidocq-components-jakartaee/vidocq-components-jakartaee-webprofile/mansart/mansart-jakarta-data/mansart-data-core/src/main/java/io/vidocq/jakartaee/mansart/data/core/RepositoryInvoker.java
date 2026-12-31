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
package io.vidocq.jakartaee.mansart.data.core;

/**
 * What the repository implementation {@code mansart-data-processor} generates implements besides its repository: it
 * runs a method the repository interface declares by a plain call compiled in the application's module. A tool that
 * holds the repository bean and its methods, such as the Vidocq dev console, calls them through this interface,
 * which its module can read, instead of {@code Method.invoke}: the repository's package needs neither {@code opens}
 * nor {@code exports} for it.
 *
 * <p>The call goes through {@code this}, so the interceptors of the bean (an inherited {@code @Transactional}) apply
 * as they do to a direct call. A class-level interceptor binding applies to {@link #invoke} too.
 *
 * <p>A repository implemented without the processor (Mansart's run-time path, another implementation) does not
 * implement it; a tool then falls back to reflection, which needs the package opened.
 */
public interface RepositoryInvoker {

    /**
     * Runs the method of the repository interface named {@code method} whose erased parameter types are
     * {@code parameterTypes}, as {@code Method.getName()} and {@code Method.getParameterTypes()} give them.
     *
     * @param method         the method's name
     * @param parameterTypes its erased parameter types
     * @param arguments      the arguments, in order, boxed
     * @return what the method returns, boxed; {@code null} for a {@code void} method
     * @throws IllegalArgumentException         when the repository interface declares no such method
     * @throws java.lang.reflect.UndeclaredThrowableException around a checked exception the method throws; an
     *                                          unchecked one is thrown as it is
     */
    Object invoke(String method, Class<?>[] parameterTypes, Object[] arguments);
}
