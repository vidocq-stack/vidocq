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

import jakarta.servlet.ServletException;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.server.ServerApplicationConfig;
import jakarta.websocket.server.ServerEndpointConfig;

import java.lang.reflect.Modifier;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The endpoints the scan of a web application found, and those of them it deploys (Jakarta WebSocket 2.2 section
 * 6.2): every annotated one, or what its {@link ServerApplicationConfig}s choose, each among the classes of its own
 * archive.
 */
final class ScannedEndpoints {

    private static final System.Logger LOG = System.getLogger(ScannedEndpoints.class.getName());

    private final FoyServerContainer container;
    private final List<Class<? extends ServerApplicationConfig>> choices = new ArrayList<>();
    private final List<Class<? extends Endpoint>> programmatic = new ArrayList<>();
    private final List<Class<?>> annotated = new ArrayList<>();

    /** @param classes what the scan found, in any order */
    ScannedEndpoints(Collection<Class<?>> classes, FoyServerContainer container) {
        this.container = container;
        classes.stream().sorted(Comparator.comparing(Class::getName)).forEach(this::add);
    }

    private void add(Class<?> type) {
        boolean concrete = (type.getModifiers() & Modifier.ABSTRACT) == 0;
        boolean open = (type.getModifiers() & Modifier.PUBLIC) != 0;
        if (ServerApplicationConfig.class.isAssignableFrom(type)) {
            if (concrete) {
                choices.add(type.asSubclass(ServerApplicationConfig.class));
            }
        } else if (Endpoint.class.isAssignableFrom(type)) {
            if (concrete && open) {
                programmatic.add(type.asSubclass(Endpoint.class));
            }
        } else if (container.isAnnotatedEndpoint(type)) {
            annotated.add(type);
        } else {
            LOG.log(System.Logger.Level.WARNING, () -> "The WebSocket endpoint is not deployed: "
                    + FoyServerContainer.notAnAnnotatedEndpoint(type));
        }
    }

    /**
     * Deploys the endpoints.
     *
     * @throws ServletException when one is refused, or a {@link ServerApplicationConfig} cannot be created: the
     *                          application does not start (section 5.2.1)
     */
    void deploy() throws ServletException {
        Set<Class<?>> classes = new LinkedHashSet<>(choices.isEmpty() ? annotated : List.of());
        Set<ServerEndpointConfig> configs = new LinkedHashSet<>();
        for (Class<? extends ServerApplicationConfig> type : choices) {
            ServerApplicationConfig choice = container.newComponent(type);
            Object archive = archiveOf(type);
            Predicate<Class<?>> ofTheArchive = each -> archive.equals(archiveOf(each));
            addAll(configs, choice.getEndpointConfigs(
                    programmatic.stream().filter(ofTheArchive).collect(Collectors.toSet())));
            addAll(classes, choice.getAnnotatedEndpointClasses(
                    annotated.stream().filter(ofTheArchive).collect(Collectors.toSet())));
        }
        try {
            for (Class<?> type : classes) {
                container.addEndpoint(type);
            }
            for (ServerEndpointConfig config : configs) {
                container.addEndpoint(config);
            }
        } catch (DeploymentException e) {
            throw new ServletException("A WebSocket endpoint of the application is refused: " + e.getMessage(), e);
        }
    }

    /** Adds what the application chose; the API does not say that it may answer {@code null}, taken as nothing. */
    private static <T> void addAll(Set<T> all, Set<T> chosen) {
        if (chosen != null) {
            all.addAll(chosen);
        }
    }

    /** The jar or the directory {@code type} comes from; its Java module where the runtime keeps no location. */
    private static Object archiveOf(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        return source != null && source.getLocation() != null ? source.getLocation().toExternalForm()
                : type.getModule();
    }
}
