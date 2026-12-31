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
package io.vidocq.jakartaee.vauban.processor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** BUG-20261210-150: the test round's synthetic metadata carries the main round's. */
@DisplayName("TestRoundIndexMerge: synthetic metadata and enhancement patch")
class TestRoundIndexMergeTest {

    private static Properties props(String... keyValues) {
        var props = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            props.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return props;
    }

    @Test
    @DisplayName("the beans and observers of both rounds are kept, the round's renumbered after the main ones")
    void bothRoundsSyntheticBeansAreRenumbered() {
        var main = props("bean.0.beanClass", "a.Main0", "bean.1.beanClass", "a.Main1", "observer.0.eventType", "a.E");
        var round = props("bean.0.beanClass", "a.Test0", "bean.0.scope", "S", "observer.0.eventType", "a.T");

        var merged = TestRoundIndexMerge.mergeSynthetic(main, round);

        assertEquals("a.Main0", merged.getProperty("bean.0.beanClass"));
        assertEquals("a.Main1", merged.getProperty("bean.1.beanClass"));
        assertEquals("a.Test0", merged.getProperty("bean.2.beanClass"));
        assertEquals("S", merged.getProperty("bean.2.scope"));
        assertEquals("a.E", merged.getProperty("observer.0.eventType"));
        assertEquals("a.T", merged.getProperty("observer.1.eventType"));
        assertEquals(6, merged.size(), merged::toString);
    }

    @Test
    @DisplayName("the classes an extension left for the start are the union of both rounds'")
    void startExtensionKeysAreUnioned() {
        var main = props("startExtension.x.Ext", "a.One");
        var round = props("startExtension.x.Ext", "a.Two,a.One");

        var merged = TestRoundIndexMerge.mergeSynthetic(main, round);

        assertEquals(Set.of("a.One", "a.Two"), Set.of(merged.getProperty("startExtension.x.Ext").split(",")));
        assertEquals(2, merged.getProperty("startExtension.x.Ext").split(",").length);
    }

    @Test
    @DisplayName("merging a merged file again changes nothing: a stale test output is not doubled")
    void mergingTwiceGivesTheSameFile() {
        var main = props("bean.0.beanClass", "a.Main0", "bean.0.startExtension", "x.Ext",
                "startExtension.x.Ext", "a.One");
        var round = props("bean.0.beanClass", "a.Test0", "startExtension.x.Ext", "a.Two");

        var once = TestRoundIndexMerge.mergeSynthetic(main, round);
        var twice = TestRoundIndexMerge.mergeSynthetic(main, once);

        assertEquals(once, twice);
    }

    @Test
    @DisplayName("bean.count and observer.count give the merged numbers")
    void theCountsAreTheMergedOnes() {
        var main = props("bean.count", "1", "bean.0.beanClass", "a.Main0", "observer.count", "0");
        var round = props("bean.count", "1", "bean.0.beanClass", "a.Test0", "observer.count", "1",
                "observer.0.eventType", "a.T");

        var merged = TestRoundIndexMerge.mergeSynthetic(main, round);

        assertEquals("2", merged.getProperty("bean.count"));
        assertEquals("1", merged.getProperty("observer.count"));
    }

    @Test
    @DisplayName("identical observers a round registers on purpose are kept, as many as the round with the most")
    void identicalObserversOfARoundAreKept() {
        var main = props("observer.count", "1", "observer.0.eventType", "a.E");
        var round = props("observer.count", "2", "observer.0.eventType", "a.E", "observer.1.eventType", "a.E");

        var merged = TestRoundIndexMerge.mergeSynthetic(main, round);

        assertEquals("2", merged.getProperty("observer.count"));
        assertEquals("a.E", merged.getProperty("observer.1.eventType"));
        assertEquals(merged, TestRoundIndexMerge.mergeSynthetic(main, merged));
    }

    @Test
    @DisplayName("a round without synthetic metadata of its own gets the main one's")
    void anEmptyRoundGetsTheMainOnes() {
        var main = props("bean.0.beanClass", "a.Main0");

        assertEquals(main, TestRoundIndexMerge.mergeSynthetic(main, new Properties()));
    }

    private static AnnotationInfo annotation(String name) {
        return new AnnotationInfo(DotName.of(name), Map.of());
    }

    @Test
    @DisplayName("the enhanced classes of both rounds are kept")
    void classesOfBothRoundsAreKept() {
        var main = Map.of("a.A", List.of(annotation("x.One")));
        var round = Map.of("a.B", List.of(annotation("x.Two")));

        var merged = TestRoundIndexMerge.mergeEnhancements(main, round);

        assertEquals(Map.of("a.A", List.of(annotation("x.One")), "a.B", List.of(annotation("x.Two"))), merged);
    }

    @Test
    @DisplayName("a class enhanced in both rounds gets the additions of both, main first, each once")
    void sameClassAdditionsAreUnioned() {
        var main = Map.of("a.A", List.of(annotation("x.One"), annotation("x.Two")));
        var round = Map.of("a.A", List.of(annotation("x.Two"), annotation("x.Three")));

        var merged = TestRoundIndexMerge.mergeEnhancements(main, round);

        assertEquals(List.of(annotation("x.One"), annotation("x.Two"), annotation("x.Three")), merged.get("a.A"));
    }
}
