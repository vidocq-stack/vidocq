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
package io.vidocq.vauban.core.container;

import io.vidocq.vauban.api.InjectionContributor;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link InjectionContributor} hook: additional member injection on bean instances,
 * invoked after the {@code @Inject} members and before {@code @PostConstruct}. The Jakarta
 * EE layer (vauban-ee) uses it for {@code @Resource}; vauban-core stays CDI Lite.
 */
class InjectionContributorTest {

    static final List<String> EVENTS = new ArrayList<>();

    @Dependent
    public static class Dependency {
    }

    @Dependent
    public static class Ordered {
        @Inject
        Dependency injected;

        Dependency contributed;

        @PostConstruct
        void postConstruct() {
            EVENTS.add("postConstruct");
        }
    }

    @Dependent
    public static class Neighbour {
        @Inject
        Ordered ordered;
    }

    @Test
    void theContributorRunsAfterTheInjectMembersAndBeforePostConstruct() {
        EVENTS.clear();
        InjectionContributor contributor = (instance, beanClass) -> {
            EVENTS.add("contribute:" + beanClass.getSimpleName());
            if (instance instanceof Ordered ordered) {
                ordered.contributed = ordered.injected;
            }
        };
        try (var container = VaubanContainer.builder()
                .addBeanClass(Dependency.class)
                .addBeanClass(Ordered.class)
                .addInjectionContributor(contributor)
                .build()) {
            var ordered = container.select(Ordered.class);

            var contributeAt = EVENTS.indexOf("contribute:Ordered");
            var postConstructAt = EVENTS.indexOf("postConstruct");
            assertTrue(contributeAt >= 0, "the contributor saw Ordered: " + EVENTS);
            assertTrue(contributeAt < postConstructAt,
                    "the contributor runs before @PostConstruct: " + EVENTS);
            assertSame(ordered.injected, ordered.contributed,
                    "the @Inject members are already set when the contributor runs");
        }
    }

    @Test
    void everyCreatedInstanceGoesThroughTheContributor() {
        var seen = new ArrayList<String>();
        InjectionContributor contributor = (instance, beanClass) -> seen.add(beanClass.getSimpleName());
        try (var container = VaubanContainer.builder()
                .addBeanClass(Dependency.class)
                .addBeanClass(Ordered.class)
                .addBeanClass(Neighbour.class)
                .addInjectionContributor(contributor)
                .build()) {
            container.select(Neighbour.class);

            assertEquals(List.of("Dependency", "Ordered", "Neighbour"), seen,
                    "each created instance is contributed, dependencies first");
        }
    }
}
