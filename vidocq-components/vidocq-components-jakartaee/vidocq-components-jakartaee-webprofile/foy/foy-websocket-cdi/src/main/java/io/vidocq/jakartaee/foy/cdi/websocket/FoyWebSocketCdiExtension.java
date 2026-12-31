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
package io.vidocq.jakartaee.foy.cdi.websocket;

import io.vidocq.jakartaee.foy.spi.cdi.DefaultScope;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.server.ServerEndpoint;

/**
 * Makes the {@code @ServerEndpoint} and {@code @ClientEndpoint} classes of an application CDI beans, so that they are
 * injected and intercepted (Jakarta WebSocket 2.2 section 7.1.1): one without a scope becomes {@code @Dependent}, one
 * instance per connection, which Foy destroys with it. One that has a scope or a stereotype keeps it. A programmatic
 * endpoint declares its scope itself: CDI does not discover a class without an annotation. A client endpoint the
 * application gives as an instance gets no injection (Javadoc of {@code WebSocketContainer}).
 */
public class FoyWebSocketCdiExtension implements BuildCompatibleExtension {

    /** Public no-arg constructor, required by {@code ServiceLoader}. */
    public FoyWebSocketCdiExtension() {
        // no state
    }

    /** @param type a class annotated with {@code @ServerEndpoint}, {@code @ClientEndpoint} or both */
    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = {ServerEndpoint.class, ClientEndpoint.class})
    public void annotatedEndpoint(ClassConfig type) {
        DefaultScope.dependent(type);
    }
}
