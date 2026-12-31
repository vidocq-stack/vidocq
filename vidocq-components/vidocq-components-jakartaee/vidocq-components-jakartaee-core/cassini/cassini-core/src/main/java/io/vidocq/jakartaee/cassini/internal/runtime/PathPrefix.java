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
package io.vidocq.jakartaee.cassini.internal.runtime;

import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.core.Application;

/**
 * The path an application is served under: the {@code rootPath} of the SE bootstrap followed by the
 * {@link ApplicationPath}, or the context path of a transport. Written {@code /root/api}: a leading slash, no trailing
 * one, and {@code ""} for an application served at the root.
 */
public final class PathPrefix {

    private PathPrefix() {
    }

    /** The prefix of {@code application} behind {@code rootPath}, which may be null or {@code "/"} for none. */
    public static String of(String rootPath, Application application) {
        ApplicationPath path = application.getClass().getAnnotation(ApplicationPath.class);
        return normalized(rootPath) + normalized(path == null ? null : path.value());
    }

    /** {@code path} with a leading slash and without a trailing one; {@code ""} for null, {@code ""} and {@code "/"}. */
    public static String normalized(String path) {
        if (path == null) return "";
        int start = 0;
        int end = path.length();
        while (start < end && path.charAt(start) == '/') start++;
        while (end > start && path.charAt(end - 1) == '/') end--;
        return start == end ? "" : '/' + path.substring(start, end);
    }

    /**
     * The part of {@code path} below {@code prefix}, {@code "/"} for the prefix itself, or null when {@code path} is
     * not below it. A prefix ends at a path segment: {@code /apis} is not below {@code /api}.
     *
     * @param prefix a {@link #normalized} prefix
     * @param path   the raw path of a request; null and {@code ""} are {@code "/"}
     */
    public static String below(String prefix, String path) {
        String raw = path == null || path.isEmpty() ? "/" : path;
        if (prefix.isEmpty()) return raw;
        if (!raw.startsWith(prefix)) return null;
        if (raw.length() == prefix.length()) return "/";
        return raw.charAt(prefix.length()) == '/' ? raw.substring(prefix.length()) : null;
    }
}
