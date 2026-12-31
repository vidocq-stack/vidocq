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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.context.CassiniUriInfo;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The caches of parsed {@code Content-Type} and {@code Accept} values were bounded by their count only: 1024 entries of
 * an 8 KiB header each retained about 736 MB, before authentication (vidocq-security-scans#134, scan finding
 * {@code 20261203-F12}). A value longer than {@value MediaTypes#MAX_CACHED_LENGTH} characters is now parsed each time
 * it comes and kept by no cache, nor are the tokens of such an {@code Accept}; the values of a deployment and of real
 * clients are shorter, and stay cached. The base URIs, keyed on the {@code Host} of the request, follow the same rule.
 */
class ClientValueCacheTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** An {@code Accept} of {@code count} distinct media types, {@code x0/y0, x1/y1, ...}. */
    private static String accept(int count) {
        return IntStream.range(0, count).mapToObj(i -> "x" + i + "/y" + i).collect(Collectors.joining(","));
    }

    @Test
    void aLongAcceptIsParsedEachTimeAndKeptByNoCache() {
        String header = accept(1000);
        int parses = MediaTypes.cachedParses();
        List<MediaType> first = MediaTypes.parseList(header);
        assertEquals(1000, first.size());
        assertEquals(new MediaType("x999", "y999"), first.get(999));
        assertNotSame(first, MediaTypes.parseList(header), "the list of a long Accept is not cached");
        assertEquals(parses, MediaTypes.cachedParses(), "the tokens of a long Accept are not cached either");
    }

    @Test
    void aLongContentTypeIsParsedEachTimeAndKeptByNoCache() {
        String contentType = "text/plain;" + IntStream.range(0, 300).mapToObj(i -> "p" + i + "=v")
                .collect(Collectors.joining(";"));
        int parses = MediaTypes.cachedParses();
        MediaType first = MediaTypes.parse(contentType);
        assertEquals(300, first.getParameters().size());
        assertNotSame(first, MediaTypes.parse(contentType));
        assertEquals(parses, MediaTypes.cachedParses());
    }

    @Test
    void theShortValuesOfRealClientsStayCached() {
        String browser = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,"
                + "image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7";
        assertSame(MediaTypes.parseList(browser), MediaTypes.parseList(browser));
        assertSame(MediaTypes.parse("application/json; charset=UTF-8"),
                MediaTypes.parse("application/json; charset=UTF-8"));
    }

    @Test
    void aLongHostGivesABaseUriThatIsKeptByNoCache() throws Exception {
        String host = "h" + "x".repeat(400) + ".example";
        int kept = CassiniUriInfo.cachedBaseUris();
        URI first = CassiniUriInfo.baseUri("http", host, "/app");
        assertEquals(URI.create("http://" + host + "/app/"), first);
        assertNotSame(first, CassiniUriInfo.baseUri("http", host, "/app"));
        assertEquals(kept, CassiniUriInfo.cachedBaseUris());
        assertSame(CassiniUriInfo.baseUri("http", "localhost:8080", "/app"),
                CassiniUriInfo.baseUri("http", "localhost:8080", "/app"));
    }
}
