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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves the {@code propagated}/{@code cleared}/{@code unchanged} lists of a
 * {@link ContextServiceDefinition} into a per-provider-type treatment map
 * (PLAN.md H4). The spec rules implemented here (spec javadoc of
 * {@link ContextServiceDefinition}):
 * <ul>
 * <li>overlap of the same context type across the lists is an error;</li>
 * <li>if {@code Remaining} is in none of the lists, it is implicitly appended
 * to {@code cleared};</li>
 * <li>{@code Remaining} stands for every provider type not explicitly listed.</li>
 * </ul>
 */
public final class ContextTreatments {

    private ContextTreatments() {
    }

    /**
     * The treatment of each discovered provider type.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static Map<String, ContextTreatment> resolve(List<ThreadContextProvider> providers,
            Set<String> propagated, Set<String> cleared, Set<String> unchanged) {
        String remaining = ContextServiceDefinition.ALL_REMAINING;
        refuseOverlap(propagated, cleared, unchanged);
        boolean remainingListed = propagated.contains(remaining) || cleared.contains(remaining)
                || unchanged.contains(remaining);
        Set<String> effectiveCleared = remainingListed ? cleared : union(cleared, remaining);

        Map<String, ContextTreatment> treatments = new HashMap<>();
        for (ThreadContextProvider provider : providers) {
            String type = provider.getThreadContextType();
            treatments.put(type, treatmentOf(type, propagated, effectiveCleared, unchanged, remaining));
        }
        return treatments;
    }

    /** The treatment of one provider type: explicit lists first, then {@code Remaining}. */
    private static ContextTreatment treatmentOf(String type, Set<String> propagated, Set<String> effectiveCleared,
            Set<String> unchanged, String remaining) {
        if (propagated.contains(type)) {
            return ContextTreatment.PROPAGATED;
        }
        if (effectiveCleared.contains(type)) {
            return ContextTreatment.CLEARED;
        }
        if (unchanged.contains(type)) {
            return ContextTreatment.UNCHANGED;
        }
        if (propagated.contains(remaining)) {
            return ContextTreatment.PROPAGATED;
        }
        if (effectiveCleared.contains(remaining)) {
            return ContextTreatment.CLEARED;
        }
        return ContextTreatment.UNCHANGED;
    }

    /** A context type in several lists is an error (spec javadoc). */
    private static void refuseOverlap(Set<String> propagated, Set<String> cleared, Set<String> unchanged) {
        Set<String> seen = new HashSet<>();
        for (Set<String> list : List.of(propagated, cleared, unchanged)) {
            for (String type : list) {
                if (!seen.add(type)) {
                    throw new IllegalArgumentException("context type '" + type
                            + "' appears in several of propagated/cleared/unchanged");
                }
            }
        }
    }

    private static Set<String> union(Set<String> list, String extra) {
        Set<String> copy = new HashSet<>(list);
        copy.add(extra);
        return copy;
    }
}
