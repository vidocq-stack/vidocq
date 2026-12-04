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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The mounts and routes on a listener neither the configuration nor an extension declares: no server would ever serve
 * them, and {@code vidocq.servlet.listener=nope} gave an application that answers 404 everywhere (BUG-20261204-71).
 *
 * <p>{@value ChappeListener#DEFAULT} alone is a warning: it is where an extension mounts when no key names a listener,
 * so an application may leave it out of {@code vidocq.chappe.listeners} and not miss what went there.</p>
 */
final class UndeclaredListeners {

    private static final System.Logger LOG = System.getLogger(UndeclaredListeners.class.getName());
    private static final String LISTENERS_KEY = "vidocq.chappe.listeners";

    private UndeclaredListeners() {}

    /**
     * Checks every listener {@code mountPoint} holds a mount or a route for, once all are declared.
     *
     * @param https whether the {@value ChappeListener#HTTPS} listener starts, which serves the mounts of
     *              {@value ChappeListener#DEFAULT}
     * @throws IllegalStateException when one is declared nowhere, naming the keys that name it
     */
    static void check(ChappeMountPoint mountPoint, VidocqConfig config, boolean https) {
        Set<String> declared = mountPoint.declarations().stream().map(d -> d.listener().name())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (String name : mountPoint.routedListeners()) {
            if (declared.contains(name)) {
                continue;
            }
            if (!ChappeListener.DEFAULT.equals(name)) {
                throw undeclared(name, declared, config);
            }
            if (!https) {
                LOG.log(System.Logger.Level.WARNING, LISTENERS_KEY + " does not list '" + name
                        + "': what is mounted on it is not served");
            }
        }
    }

    private static IllegalStateException undeclared(String name, Set<String> declared, VidocqConfig config) {
        List<String> keys = new ArrayList<>();
        for (String key : config.getPropertyNames()) {
            if (key.startsWith("vidocq.") && key.endsWith(".listener")
                    && config.getValue(key).filter(name::equals).isPresent()) {
                keys.add(key + "=" + name);
            }
        }
        keys.sort(null);
        String named = keys.isEmpty() ? "" : " (" + String.join(", ", keys) + ")";
        if (ChappeListener.HTTPS.equals(name)) {
            return new IllegalStateException("nothing can be mounted on the listener '" + name + "'" + named
                    + ": it serves the mounts of the '" + ChappeListener.DEFAULT + "' listener over TLS. Name '"
                    + ChappeListener.DEFAULT + "'");
        }
        return new IllegalStateException("no listener is named '" + name + "', so what is mounted on it would never be"
                + " served" + named + ". The listeners are: " + String.join(", ", declared) + ". Name one of them, or"
                + " add '" + name + "' to " + LISTENERS_KEY + ", with its port in vidocq.chappe.listener." + name
                + ".port");
    }
}
