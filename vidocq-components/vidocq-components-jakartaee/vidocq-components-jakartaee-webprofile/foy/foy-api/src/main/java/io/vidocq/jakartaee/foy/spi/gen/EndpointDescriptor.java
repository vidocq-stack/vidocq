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

import java.util.List;

/**
 * The annotations of a WebSocket endpoint class, as plain values: it names no type of {@code jakarta.websocket}, which
 * an application without WebSocket does not have.
 *
 * @param path         the path of the endpoint, relative to the web application, {@code null} for a client endpoint
 * @param subprotocols the subprotocols it supports, by preference
 * @param encoders     the encoder classes, in order
 * @param decoders     the decoder classes, in order
 * @param configurator the configurator class, {@code null} for the container default
 * @param methods      the annotated methods
 */
public record EndpointDescriptor(String path, List<String> subprotocols, List<Class<?>> encoders,
                                 List<Class<?>> decoders, Class<?> configurator, List<Method> methods) {

    /** When a method is called. */
    public enum Kind {
        /** {@code @OnOpen}. */
        OPEN,
        /** {@code @OnMessage}. */
        MESSAGE,
        /** {@code @OnClose}. */
        CLOSE,
        /** {@code @OnError}. */
        ERROR
    }

    /** What a parameter receives. */
    public enum Role {
        /** The session of the connection. */
        SESSION,
        /** The configuration of the endpoint. */
        CONFIG,
        /** Why the session closes. */
        CLOSE_REASON,
        /** The error. */
        THROWABLE,
        /** The message, or a part of it. */
        MESSAGE,
        /** Whether the part of the message is the last one. */
        LAST,
        /** The value of a path variable ({@code @PathParam}). */
        PATH_PARAMETER
    }

    /**
     * One annotated method.
     *
     * @param name           its name, for the messages
     * @param kind           when it is called
     * @param maxMessageSize the largest message it takes, negative for no limit of its own
     * @param returnType     its return type, erased
     * @param parameters     its parameters, in order
     */
    public record Method(String name, Kind kind, long maxMessageSize, Class<?> returnType,
                         List<Parameter> parameters) {

        /** Copies the list. */
        public Method {
            parameters = List.copyOf(parameters);
        }
    }

    /**
     * One parameter of an annotated method.
     *
     * @param role what it receives
     * @param type its type, erased
     * @param name the path variable of a {@link Role#PATH_PARAMETER}, {@code null} for another role
     */
    public record Parameter(Role role, Class<?> type, String name) {
    }

    /** Copies the lists. */
    public EndpointDescriptor {
        subprotocols = List.copyOf(subprotocols);
        encoders = List.copyOf(encoders);
        decoders = List.copyOf(decoders);
        methods = List.copyOf(methods);
    }
}
