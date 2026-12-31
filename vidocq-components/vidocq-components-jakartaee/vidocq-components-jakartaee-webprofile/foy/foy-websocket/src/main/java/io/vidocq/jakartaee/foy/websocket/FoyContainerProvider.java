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

import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.WeakHashMap;

/**
 * Gives the container of the application whose class loader is the calling thread's context one, and a new container
 * without server endpoints elsewhere (WEBSOCKET.md section 10.5).
 */
public final class FoyContainerProvider extends ContainerProvider {

    /** The deployed containers by application class loader; neither is kept alive. */
    private static final Map<ClassLoader, WeakReference<FoyServerContainer>> DEPLOYED =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    protected WebSocketContainer getContainer() {
        WeakReference<FoyServerContainer> deployed = DEPLOYED.get(Thread.currentThread().getContextClassLoader());
        FoyServerContainer container = deployed == null ? null : deployed.get();
        return container != null ? container : new FoyWebSocketContainer(
                ServiceLoader.load(ComponentInstantiator.class).findFirst().orElse(null), SessionLimits.DEFAULTS,
                ServiceLoader.load(WebSocketConnector.class).findFirst().orElse(null));
    }

    /**
     * Makes {@code container} the one of the application of {@code loader}, until {@link #undeployed}. Two
     * applications of one loader get the last one deployed.
     */
    static void deployed(ClassLoader loader, FoyServerContainer container) {
        DEPLOYED.put(loader, new WeakReference<>(container));
    }

    /** Forgets {@code container}, unless another application of {@code loader} replaced it. */
    static void undeployed(ClassLoader loader, FoyServerContainer container) {
        DEPLOYED.computeIfPresent(loader, (_, deployed) -> deployed.refersTo(container) ? null : deployed);
    }
}
