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
package io.vidocq.jakartaee.foy.processor;

import java.util.List;

/**
 * Compile-time model of an annotated WebSocket endpoint: what its companion says of it. The types are Java source
 * names, erased.
 *
 * @param path         the path of {@code @ServerEndpoint}, {@code null} for a {@code @ClientEndpoint}
 * @param subprotocols the subprotocols
 * @param encoders     the encoder classes
 * @param decoders     the decoder classes
 * @param configurator the configurator class, {@code null} for the default one
 * @param methods      the annotated methods
 */
record EndpointModel(String path, List<String> subprotocols, List<String> encoders, List<String> decoders,
                     String configurator, List<Method> methods) {

    /** Mirrors {@code EndpointDescriptor.Kind} by constant name. */
    enum Kind { OPEN, MESSAGE, CLOSE, ERROR }

    /** Mirrors {@code EndpointDescriptor.Role} by constant name. */
    enum Role { SESSION, CONFIG, CLOSE_REASON, THROWABLE, MESSAGE, LAST, PATH_PARAMETER }

    /**
     * One annotated method.
     *
     * @param declaring      the class a static method is called on, {@code null} for an instance method
     * @param maxMessageSize the limit of {@code @OnMessage}, negative for none
     */
    record Method(String name, String declaring, Kind kind, long maxMessageSize, String returnType,
                  List<Parameter> parameters) {
    }

    /**
     * One parameter.
     *
     * @param name the path variable of a {@link Role#PATH_PARAMETER}, else {@code null}
     */
    record Parameter(Role role, String type, String name) {
    }
}
