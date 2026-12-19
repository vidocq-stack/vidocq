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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A MicroProfile extension requires an implementation of MicroProfile Config, not Ravel by name (Vidocq/vidocq#925):
 * {@code requires-extensions} names a capability, which any extension that {@code implements} it meets, and the
 * tooling adds the default implementation, {@code config-ravel}, only when no extension of the project implements it.
 */
class RequiredCapabilityTest {

    private static final String CONFIG = KnownExtensions.CONFIG_SPECIFICATION;

    /** A catalog with a second implementation of MicroProfile Config, which the built-in one does not have yet. */
    private static final KnownExtensions.Requirements WITH_ACME = new Catalog(
            Map.of("health-knock", List.of(CONFIG), "data-x", List.of("pool-x"), "broken", List.of("no-such-thing"),
                    "needs-y", List.of("capability-y")),
            Map.of("config-ravel", List.of(CONFIG), "config-acme", List.of(CONFIG), "y-one", List.of("capability-y")),
            Set.of("pool-x"),
            Map.of(CONFIG, "config-ravel"));

    @Test
    void aMicroProfileExtensionRequiresTheCapabilityNotRavel() {
        for (String id : List.of("fault-tolerance-heisenberg", "health-knock", "metrics-dirac", "openapi-grimm",
                "rest-client-cyrano", "telemetry-humboldt")) {
            assertEquals(List.of(CONFIG), KnownExtensions.requiredExtensions(id), id);
        }
        assertEquals(List.of(CONFIG, "rest-cassini"), KnownExtensions.requiredExtensions("jwt-cervantes"));
    }

    @Test
    void aCapabilityIsWhatAnExtensionImplements() {
        assertTrue(KnownExtensions.isCapability(CONFIG));
        assertFalse(KnownExtensions.isCapability("config-ravel"));
        assertFalse(KnownExtensions.isCapability("rest-cassini"));
        assertFalse(KnownExtensions.isCapability("no-such-thing"));
        assertEquals(List.of(CONFIG), KnownExtensions.implemented("config-ravel"));
        assertEquals(List.of(), KnownExtensions.implemented("rest-cassini"));
    }

    @Test
    void anExtensionMeetsItselfAndTheCapabilitiesItImplements() {
        assertTrue(KnownExtensions.meets("config-ravel", CONFIG));
        assertTrue(KnownExtensions.meets("rest-cassini", "rest-cassini"));
        assertTrue(KnownExtensions.meets("ravel-config", CONFIG), "a former id names the same extension");
        assertFalse(KnownExtensions.meets("rest-cassini", CONFIG));
        assertFalse(KnownExtensions.meets("config-ravel", "rest-cassini"));
    }

    @Test
    void ravelIsTheDefaultImplementationOfMicroProfileConfig() {
        assertEquals(Optional.of("config-ravel"), KnownExtensions.defaultImplementation(CONFIG));
        assertEquals(Optional.empty(), KnownExtensions.defaultImplementation("rest-cassini"));
    }

    @Test
    void withoutAnImplementationTheDefaultComesFirst() {
        assertEquals(List.of("config-ravel", "health-knock"), KnownExtensions.withRequired(List.of("health-knock")));
        assertEquals(List.of("config-ravel", "health-knock", "metrics-dirac"),
                KnownExtensions.withRequired(List.of("health-knock", "metrics-dirac")));
    }

    @Test
    void anImplementationTheProjectDeclaresMeetsTheCapability() {
        assertEquals(List.of("health-knock"), KnownExtensions.withRequired(List.of("health-knock"), Set.of("config-ravel")));
        assertEquals(List.of("health-knock"),
                KnownExtensions.withRequired(List.of("health-knock"), Set.of("config-acme"), WITH_ACME));
    }

    @Test
    void anotherImplementationAskedForMeetsItWhereverItComes() {
        assertEquals(List.of("config-acme", "health-knock"),
                KnownExtensions.withRequired(List.of("config-acme", "health-knock"), Set.of(), WITH_ACME));
        assertEquals(List.of("config-acme", "health-knock"),
                KnownExtensions.withRequired(List.of("health-knock", "config-acme"), Set.of(), WITH_ACME));
        assertEquals(List.of("config-ravel", "health-knock"),
                KnownExtensions.withRequired(List.of("health-knock"), Set.of(), WITH_ACME));
    }

    @Test
    void aRequiredExtensionIsStillAddedByItsId() {
        assertEquals(List.of("pool-x", "data-x"), KnownExtensions.withRequired(List.of("data-x"), Set.of(), WITH_ACME));
        assertEquals(List.of("data-x"), KnownExtensions.withRequired(List.of("data-x"), Set.of("pool-x"), WITH_ACME));
    }

    @Test
    void aRequiredNameThatIsNeitherAnExtensionNorACapabilityIsRefused() {
        List<String> broken = List.of("broken");
        Set<String> none = Set.of();
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> KnownExtensions.withRequired(broken, none, WITH_ACME));
        assertTrue(refused.getMessage().contains("broken requires no-such-thing"), refused.getMessage());
    }

    @Test
    void aCapabilityWithoutDefaultIsMetOnlyByAnImplementationAskedFor() {
        assertEquals(List.of("y-one", "needs-y"),
                KnownExtensions.withRequired(List.of("needs-y", "y-one"), Set.of(), WITH_ACME));
        List<String> needsY = List.of("needs-y");
        Set<String> none = Set.of();
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> KnownExtensions.withRequired(needsY, none, WITH_ACME));
        assertTrue(refused.getMessage().contains("needs-y requires capability-y"), refused.getMessage());
    }

    /** {@code required}, {@code implemented} and the extensions that implement nothing, by id. */
    private record Catalog(Map<String, List<String>> required, Map<String, List<String>> implemented,
                           Set<String> others, Map<String, String> defaults) implements KnownExtensions.Requirements {

        @Override
        public boolean isExtension(String name) {
            return required.containsKey(name) || implemented.containsKey(name) || others.contains(name);
        }

        @Override
        public boolean isCapability(String name) {
            return implemented.values().stream().anyMatch(capabilities -> capabilities.contains(name));
        }

        @Override
        public List<String> requiredBy(String id) {
            return required.getOrDefault(id, List.of());
        }

        @Override
        public List<String> implementedBy(String id) {
            return implemented.getOrDefault(id, List.of());
        }

        @Override
        public Optional<String> defaultImplementation(String capability) {
            return Optional.ofNullable(defaults.get(capability));
        }
    }
}
