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
package io.vidocq.jakartaee.champollion.jsonb.spi;

import jakarta.json.bind.JsonbException;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;

/**
 * Fills a {@link Set} with the elements of a JSON array, and refuses an array whose elements do not spread in the set.
 *
 * <p>A hash set searches the elements of one bin one by one with {@code equals} when they are not
 * {@link Comparable}: a document that gives many distinct elements the same hash code (content-derived hash codes of
 * records, lists, maps can be made to collide) costs the square of its size. No more than
 * {@value #MAX_EQUAL_HASH_CODES} distinct elements with one hash code are taken; the next one is refused with a
 * {@link JsonbException}. Elements that are {@code Comparable}, and sorted sets, are ordered by the set itself and are
 * not counted.</p>
 *
 * <p>Public because it is referenced by generated Java code in third-party packages. The runtime uses it too.</p>
 */
public final class SetElements<E> {

    /** The most distinct elements of a set that may share one hash code. */
    public static final int MAX_EQUAL_HASH_CODES = 256;

    private final Set<E> set;
    private final boolean counted;
    private Map<Integer, int[]> sharing;

    public SetElements(Set<E> set) {
        this.set = set;
        this.counted = !(set instanceof SortedSet<?>);
    }

    /** Adds {@code element} to the set, or throws when too many elements of the set share its hash code. */
    public void add(E element) {
        if (!counted || element == null || element instanceof Comparable<?>) {
            set.add(element);
            return;
        }
        if (set.add(element)) {
            if (sharing == null) sharing = new HashMap<>();
            int[] count = sharing.computeIfAbsent(element.hashCode(), _ -> new int[1]);
            if (++count[0] > MAX_EQUAL_HASH_CODES) {
                throw new JsonbException("A set takes at most " + MAX_EQUAL_HASH_CODES
                        + " distinct elements with the same hash code");
            }
        }
    }
}
