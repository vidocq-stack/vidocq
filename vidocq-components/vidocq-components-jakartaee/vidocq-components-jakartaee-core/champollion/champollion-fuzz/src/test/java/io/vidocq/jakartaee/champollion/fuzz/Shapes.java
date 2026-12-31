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
package io.vidocq.jakartaee.champollion.fuzz;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The types the JSON-B target binds to: what a REST resource commonly takes. */
public final class Shapes {

    private Shapes() {}

    public enum Colour {
        RED,
        GREEN
    }

    public record Scalars(
            int i,
            long l,
            double d,
            boolean b,
            char c,
            String s,
            Integer boxed,
            Colour colour,
            BigInteger big,
            BigDecimal decimal) {}

    public record Times(Instant instant, LocalDate date, ZonedDateTime zoned, Duration duration) {}

    public record Tree(String name, List<Tree> children, Map<String, Tree> named) {}

    public static class Bag {
        public List<Integer> numbers;
        public Set<String> words;
        public Map<Colour, List<String>> byColour;
        public int[][] grid;
        public byte[] bytes;
        public Object any;
        public Bag next;
    }
}
