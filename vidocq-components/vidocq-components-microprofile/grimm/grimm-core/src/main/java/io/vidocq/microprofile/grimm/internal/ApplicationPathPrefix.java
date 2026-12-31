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
package io.vidocq.microprofile.grimm.internal;

import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.Paths;
import org.eclipse.microprofile.openapi.models.servers.Server;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code @ApplicationPath} of the JAX-RS application, put in front of the paths the annotations describe.
 *
 * <p>MicroProfile OpenAPI 4.1 §5.4, "Context root behavior": each global server and each path item must resolve to
 * the absolute URL of the path. The resources of an {@code @ApplicationPath("/api")} application are served under
 * {@code /api} (Jakarta REST §2.3.2), and the document has no server of its own by default, so the paths carry the
 * application path, as the other MicroProfile implementations write them. The context root of a deployment stays
 * out: the specification wants it in the servers. A runtime that knows the path it serves the resources under gives
 * it ({@link #of}), and the document then names the context root in its server unless the application declares some;
 * otherwise the application names it in {@code mp.openapi.servers}.</p>
 *
 * <p>With several {@code Application} subclasses that carry one, the first by class name wins, as the Vidocq
 * runtime mounts it (BUG-20261123-49). {@link ModelBuilder#applicationPath} reads the annotation, in the annotation
 * scan that is the documented reflective fallback; this class only works on strings and the model.</p>
 *
 * @param contextRoot     what the server names in front of the paths, {@code ""} for none
 * @param applicationPath what the paths start with, {@code ""} for none
 */
record ApplicationPathPrefix(String contextRoot, String applicationPath) {

    /**
     * What goes in the server and what goes in the paths, so that both give the path the resources are served under.
     * The runtime may serve them under {@code /shop/api} for an {@code @ApplicationPath("/api")}: {@code /shop} is the
     * context root. It may also replace the application path, {@code /v2} for the same application: nothing answers
     * under {@code /api} then, so the whole of {@code /v2} is the context root (BUG-20261205-41).
     *
     * @param applicationPath the normalized {@code @ApplicationPath}
     * @param servedUnder     the path the resources are served under, or {@code null} when unknown: the application
     *                        path, then
     */
    static ApplicationPathPrefix of(String applicationPath, String servedUnder) {
        if (servedUnder == null) {
            return new ApplicationPathPrefix("", applicationPath);
        }
        String base = normalize(servedUnder);
        return base.endsWith(applicationPath)
                ? new ApplicationPathPrefix(base.substring(0, base.length() - applicationPath.length()), applicationPath)
                : new ApplicationPathPrefix(base, "");
    }

    /** Names the context root, if any, in the servers of {@code model} when it has none. */
    void addServerTo(OpenAPI model) {
        if (!contextRoot.isEmpty() && (model.getServers() == null || model.getServers().isEmpty())) {
            model.addServer(OASFactory.createObject(Server.class).url(contextRoot));
        }
    }

    /** {@code api/}, {@code /api} and {@code /api/} give {@code /api}; {@code /} and a blank value give nothing. */
    static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String path = value.strip();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.isEmpty()) {
            return "";
        }
        return path.startsWith("/") ? path : "/" + path;
    }

    /** Puts the application path in front of every path of {@code model}, in their order; nothing when it is empty. */
    void applyTo(OpenAPI model) {
        Paths paths = model.getPaths();
        if (applicationPath.isEmpty() || paths == null || paths.getPathItems() == null) {
            return;
        }
        Map<String, PathItem> prefixed = new LinkedHashMap<>();
        paths.getPathItems().forEach((path, item) -> prefixed.put(prefixed(applicationPath, path), item));
        paths.setPathItems(prefixed);
    }

    private static String prefixed(String prefix, String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return prefix;
        }
        return path.startsWith("/") ? prefix + path : prefix + "/" + path;
    }
}
