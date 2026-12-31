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
package io.vidocq.jakartaee.foy.spi.gen;

/** The calls of some methods of an application class, each known by its index. */
@FunctionalInterface
public interface MethodCalls {

    /**
     * Calls a method.
     *
     * @param method    its index
     * @param target    the instance it is called on, ignored for a static method
     * @param arguments its arguments, one for each parameter; a primitive as its boxed object
     * @return what it returns, {@code null} for {@code void}
     * @throws Throwable what it throws, as it is
     */
    @SuppressWarnings("java:S112") // the methods of an application may declare any exception
    Object call(int method, Object target, Object[] arguments) throws Throwable;
}
