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

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The rules of an endpoint path at compile time (Jakarta WebSocket 2.2 section 3.1.1): those of
 * {@code PathTemplate} in {@code foy-websocket}, which checks a path given at run time.
 *
 * @param variables the names of the path variables
 * @param refusal   why the path is refused, {@code null} for a valid one
 */
record EndpointPath(Set<String> variables, String refusal) {

    static EndpointPath parse(String path) {
        if (!path.startsWith("/")) {
            return refused("an endpoint path starts with '/': \"" + path + "\"");
        }
        Set<String> variables = new HashSet<>();
        String[] segments = path.length() == 1 ? new String[0] : path.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            Optional<String> refusal = refusal(segments[i], i == segments.length - 1, variables);
            if (refusal.isPresent()) {
                return refused(refusal.get() + ": \"" + path + "\"");
            }
        }
        return new EndpointPath(Set.copyOf(variables), null);
    }

    private static EndpointPath refused(String why) {
        return new EndpointPath(Set.of(), why);
    }

    /** Why {@code segment} is refused, if it is; the name of a variable joins {@code variables}. */
    private static Optional<String> refusal(String segment, boolean last, Set<String> variables) {
        if (segment.isEmpty()) {
            return last && variables.isEmpty() ? Optional.empty()
                    : Optional.of("an endpoint path has no empty segment, but for a trailing '/' on a path without "
                            + "variables");
        }
        if (segment.equals(".") || segment.equals("..")) {
            return Optional.of("an endpoint path has no '.' or '..' segment");
        }
        if (!hasBrace(segment)) {
            return Optional.empty();
        }
        if (!segment.startsWith("{") || !segment.endsWith("}")) {
            return Optional.of("a path variable is a whole segment");
        }
        String name = segment.length() < 2 ? "" : segment.substring(1, segment.length() - 1);
        if (name.isEmpty() || hasBrace(name)) {
            return Optional.of("Invalid path variable '" + segment + "'");
        }
        return variables.add(name) ? Optional.empty() : Optional.of("the path variable '" + name + "' is repeated");
    }

    private static boolean hasBrace(String text) {
        return text.indexOf('{') >= 0 || text.indexOf('}') >= 0;
    }
}
