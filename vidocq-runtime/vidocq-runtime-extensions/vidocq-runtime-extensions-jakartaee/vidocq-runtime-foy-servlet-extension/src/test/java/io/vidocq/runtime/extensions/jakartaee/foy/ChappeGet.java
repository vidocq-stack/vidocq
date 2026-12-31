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
package io.vidocq.runtime.extensions.jakartaee.foy;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;

import java.net.URI;
import java.util.Map;

/**
 * A {@code GET} as Chappe hands it to Foy's handler.
 *
 * @param path   the full path, context path included
 * @param cookie the {@code Cookie} header, or {@code null} for none
 */
record ChappeGet(String path, String cookie) implements Request {

    @Override
    public HttpMethod method() {
        return HttpMethod.GET;
    }

    @Override
    public URI uri() {
        return URI.create(path);
    }

    @Override
    public String query() {
        return null;
    }

    @Override
    public HttpVersion version() {
        return HttpVersion.HTTP_1_1;
    }

    @Override
    public Headers headers() {
        Headers.Builder headers = Headers.builder().add("Host", "localhost:8080");
        if (cookie != null) {
            headers.add("Cookie", cookie);
        }
        return headers.build();
    }

    @Override
    public Body body() {
        return Body.empty();
    }

    @Override
    public Map<String, String> pathParams() {
        return Map.of();
    }

    @Override
    public Map<String, String> queryParams() {
        return Map.of();
    }
}
