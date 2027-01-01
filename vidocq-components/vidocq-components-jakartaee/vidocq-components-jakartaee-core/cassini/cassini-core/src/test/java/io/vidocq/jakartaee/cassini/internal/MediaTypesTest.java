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

import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaTypesTest {

    @Test
    void parsesSimpleType() {
        MediaType mt = MediaTypes.parse("application/json");
        assertEquals("application", mt.getType());
        assertEquals("json", mt.getSubtype());
    }

    @Test
    void parsesParameters() {
        MediaType mt = MediaTypes.parse("text/plain;charset=UTF-8;q=0.5");
        assertEquals("UTF-8", mt.getParameters().get("charset"));
        assertEquals(0.5, MediaTypes.quality(mt));
    }

    @Test
    void wildcardMatchesAnything() {
        assertTrue(MediaTypes.matches(MediaType.WILDCARD_TYPE, MediaTypes.parse("application/json")));
        assertTrue(MediaTypes.matches(MediaTypes.parse("text/*"), MediaTypes.parse("text/plain")));
        assertFalse(MediaTypes.matches(MediaTypes.parse("text/*"), MediaTypes.parse("application/json")));
    }

    @Test
    void pickProducedPrefersSpecific() {
        List<MediaType> accepts = List.of(
                MediaTypes.parse("text/*;q=0.5"),
                MediaTypes.parse("application/json;q=0.9"));
        List<MediaType> produces = List.of(
                MediaTypes.parse("application/json"),
                MediaTypes.parse("text/plain"));
        Optional<MediaType> best = MediaTypes.pickProduced(accepts, produces);
        assertTrue(best.isPresent());
        assertEquals("application/json", best.get().getType() + "/" + best.get().getSubtype());
    }

    @Test
    void pickProducedReturnsEmptyWhenNoOverlap() {
        List<MediaType> accepts = List.of(MediaTypes.parse("image/png"));
        List<MediaType> produces = List.of(MediaTypes.parse("application/json"));
        assertTrue(MediaTypes.pickProduced(accepts, produces).isEmpty());
    }

    @Test
    void consumesMatchesAllowsEmpty() {
        assertTrue(MediaTypes.consumesMatches(MediaTypes.parse("application/json"), List.of()));
    }

    @Test
    void formatRoundtrip() {
        MediaType mt = new MediaType("application", "json", java.util.Map.of("charset", "UTF-8"));
        assertTrue(MediaTypes.format(mt).startsWith("application/json;charset=UTF-8"));
    }

    // The same few header strings and declared types come back on every request: parsing them
    // again each time (two splits, a HashMap, a MediaType with its TreeMap) was 8 to 12 parses
    // per request on the REST benchmark (VidocqTools/vidocq-benchmarks). A parsed MediaType is immutable, so it can be shared.

    @Test
    void parseReturnsTheSameMediaTypeForTheSameString() {
        assertSame(MediaTypes.parse("application/json"), MediaTypes.parse("application/json"));
        assertSame(MediaTypes.parse("text/plain;charset=UTF-8"), MediaTypes.parse("text/plain;charset=UTF-8"));
    }

    @Test
    void aSharedMediaTypeCannotBeMutated() {
        java.util.Map<String, String> parameters = MediaTypes.parse("text/plain;charset=UTF-8").getParameters();
        assertThrows(UnsupportedOperationException.class, () -> parameters.put("q", "0.1"));
    }

    @Test
    void theParseCacheIsBounded() {
        for (int i = 0; i < 5_000; i++) MediaTypes.parse("application/x-" + i);
        assertTrue(MediaTypes.cachedParses() <= 1_024, "cached parses: " + MediaTypes.cachedParses());
    }

    @Test
    void parseListReturnsTheSameListForTheSameHeader() {
        String accept = "text/html,application/json;q=0.9,*/*;q=0.1";
        assertSame(MediaTypes.parseList(accept), MediaTypes.parseList(accept));
        assertEquals(3, MediaTypes.parseList(accept).size());
    }

    @Test
    void fromSetReturnsTheSameListForTheSameDeclaredTypes() {
        java.util.Set<String> produces = new java.util.LinkedHashSet<>(List.of("application/json", "text/plain"));
        assertSame(MediaTypes.fromSet(produces), MediaTypes.fromSet(produces));
        assertEquals(List.of("application/json", "text/plain"),
                MediaTypes.fromSet(produces).stream().map(MediaTypes::format).toList());
    }

    // ---- parameters with a comma, a semicolon, a quote: the wire form keeps them inside one media type ----

    @Test
    void aParameterValueThatIsNoTokenIsWrittenAsAQuotedString() {
        MediaType mt = new MediaType("text", "plain", java.util.Map.of("a", "x,text/html"));

        assertEquals("text/plain;a=\"x,text/html\"", MediaTypes.format(mt));
    }

    @Test
    void aQuoteAndABackslashOfAValueAreEscaped() {
        MediaType mt = new MediaType("text", "plain", java.util.Map.of("a", "x\"y\\z"));

        String written = MediaTypes.format(mt);

        assertEquals("text/plain;a=\"x\\\"y\\\\z\"", written);
        assertEquals("x\"y\\z", MediaTypes.parse(written).getParameters().get("a"));
    }

    @Test
    void aValueWrittenAsAQuotedStringIsReadBackWhole() {
        MediaType mt = new MediaType("text", "plain", java.util.Map.of("a", "x;y, z"));

        assertEquals("x;y, z", MediaTypes.parse(MediaTypes.format(mt)).getParameters().get("a"));
    }

    @Test
    void aControlCharacterInAParameterIsRefused() {
        MediaType mt = new MediaType("text", "plain", java.util.Map.of("a", "x\r\nSet-Cookie: a=b"));

        assertThrows(IllegalArgumentException.class, () -> MediaTypes.format(mt));
    }

    @Test
    void aParameterNameOrATypeThatIsNoTokenIsRefused() {
        MediaType badName = new MediaType("text", "plain", java.util.Map.of("a,b", "c"));
        MediaType badType = new MediaType("te,xt", "plain");
        MediaType badSubtype = new MediaType("text", "pl ain");

        assertThrows(IllegalArgumentException.class, () -> MediaTypes.format(badName));
        assertThrows(IllegalArgumentException.class, () -> MediaTypes.format(badType));
        assertThrows(IllegalArgumentException.class, () -> MediaTypes.format(badSubtype));
    }

    @Test
    void anUnquotedValueWithACommaOrASpaceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> MediaTypes.parse("text/plain;a=x,text/html"));
        assertThrows(IllegalArgumentException.class, () -> MediaTypes.parse("text/plain;a=x y"));
    }

    @Test
    void aQuotedCommaDoesNotSplitAnAcceptHeader() {
        List<MediaType> list = MediaTypes.parseList("text/plain;a=\"x,y\", text/html;q=0.5");

        assertEquals(2, list.size());
        assertEquals("x,y", list.get(0).getParameters().get("a"));
        assertEquals("text/html", list.get(1).getType() + "/" + list.get(1).getSubtype());
    }

    @Test
    void aQuotedSemicolonDoesNotEndAParameter() {
        MediaType mt = MediaTypes.parse("text/plain;a=\"x;b=y\";c=d");

        assertEquals("x;b=y", mt.getParameters().get("a"));
        assertEquals("d", mt.getParameters().get("c"));
        assertEquals(2, mt.getParameters().size());
    }

    @Test
    void theParametersOfTheCommonTypesAreWrittenAsTheyWere() {
        MediaType mt = MediaTypes.parse("multipart/form-data;boundary=----WebKitFormBoundary7MA4YWxk;charset=UTF-8");

        assertEquals("multipart/form-data;boundary=----WebKitFormBoundary7MA4YWxk;charset=UTF-8", MediaTypes.format(mt));
    }
}
