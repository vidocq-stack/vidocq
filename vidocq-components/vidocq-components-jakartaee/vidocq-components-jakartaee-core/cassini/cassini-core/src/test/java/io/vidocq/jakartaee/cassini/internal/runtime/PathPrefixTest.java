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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The path an application is served under, shared by every transport (BUG-20261204-42). */
class PathPrefixTest {

    @ApplicationPath("api/")
    static class ApiApplication extends Application { }

    @ApplicationPath("/")
    static class RootApplication extends Application { }

    @Test
    void the_root_path_comes_before_the_application_path() {
        assertEquals("/root/api", PathPrefix.of("root/", new ApiApplication()));
        assertEquals("/api", PathPrefix.of("/", new ApiApplication()));
        assertEquals("/api", PathPrefix.of(null, new ApiApplication()));
        assertEquals("/root", PathPrefix.of("/root", new RootApplication()));
        assertEquals("/root", PathPrefix.of("/root", new Application()));
        assertEquals("", PathPrefix.of("/", new RootApplication()));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "null, ''", "'', ''", "/, ''", "//, ''", "api, /api", "/api, /api", "api/, /api", "//api//, /api", "a/b/, /a/b"})
    void a_prefix_starts_with_a_slash_and_does_not_end_with_one(String path, String expected) {
        assertEquals(expected, PathPrefix.normalized(path));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "'', /hello, /hello", "'', null, /", "'', '', /",
        "/api, /api/hello, /hello", "/api, /api/, /", "/api, /api, /",
        "/api, /apis, null", "/api, /apis/hello, null", "/api, /hello, null", "/api, null, null"})
    void the_prefix_is_taken_off_up_to_a_path_segment(String prefix, String path, String expected) {
        assertEquals(expected, PathPrefix.below(prefix, path));
    }
}
