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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.websocket.server.ServerEndpointConfig.Configurator;

/**
 * Whom the endpoint instances belong to. A configurator that overrides {@code getEndpointInstance} owns those it
 * returns, even one it got from the container: it may give the same one to several connections, so Foy does not destroy
 * it with a connection. The others belong to their connection.
 */
final class EndpointOwnership {

    private static final System.Logger LOG = System.getLogger(EndpointOwnership.class.getName());

    /** Whether a configurator class overrides the method, read once for each class from its class file. */
    private static final ClassValue<Boolean> OVERRIDES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> configurator) {
            Class<?> type = configurator;
            while (type != Configurator.class && type != DefaultConfigurator.class) {
                if (declaresTheMethod(type)) {
                    return true;
                }
                type = type.getSuperclass();
            }
            return false;
        }
    };

    private EndpointOwnership() {
    }

    /** Whether the instances {@code configurator} returns are its own; so are those of one whose class file is missing. */
    static boolean isOf(Configurator configurator) {
        return OVERRIDES.get(configurator.getClass());
    }

    private static boolean declaresTheMethod(Class<?> type) {
        try {
            return TypeArguments.classFile(type).methods().stream()
                    .anyMatch(method -> method.methodName().equalsString("getEndpointInstance")
                            && method.methodType().equalsString("(Ljava/lang/Class;)Ljava/lang/Object;"));
        } catch (IllegalStateException e) {
            LOG.log(System.Logger.Level.DEBUG, "The endpoint instances are left to their configurator", e);
            return true;
        }
    }
}
