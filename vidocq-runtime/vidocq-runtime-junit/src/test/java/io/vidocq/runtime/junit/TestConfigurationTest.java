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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The configuration of a {@code @VidocqTest} class is read from its class file, before JUnit loads it. */
class TestConfigurationTest {

    private final ClassLoader loader = getClass().getClassLoader();

    @Test
    void aClassWithoutTheAnnotationHasNoConfiguration() {
        assertEquals(Optional.empty(), TestConfiguration.of(PlainFixture.class.getName(), loader));
    }

    @Test
    void theDefaultConfigurationHasNoProperties() {
        assertEquals(Optional.of(new TestConfiguration(List.of())),
                TestConfiguration.of(DefaultConfigurationFixture.class.getName(), loader));
    }

    @Test
    void thePropertiesAreReadWithoutInitialisingTheClass() {
        // naming the class by its string: a class literal of ExplodingFixture would not initialise it either, but
        // the test must never touch the class itself
        assertEquals(Optional.of(new TestConfiguration(List.of("x=1"))),
                TestConfiguration.of("io.vidocq.runtime.junit.ExplodingFixture", loader));
    }

    @Test
    void aSubclassInheritsTheConfiguration() {
        assertEquals(Optional.of(new TestConfiguration(List.of("a=1", "b=2"))),
                TestConfiguration.of(SubclassFixture.class.getName(), loader));
    }

    @Test
    void aNestedClassHasItsOuterClassConfiguration() {
        assertEquals(Optional.of(new TestConfiguration(List.of("outer=1"))),
                TestConfiguration.of(OuterFixture.Inner.class.getName(), loader));
    }

    @Test
    void twoOrdersOfTheSamePropertiesAreOneConfiguration() {
        assertEquals(TestConfiguration.of(ConfiguredFixture.class.getName(), loader),
                TestConfiguration.of(SameConfigurationOtherOrderFixture.class.getName(), loader));
    }

    @Test
    void aClassThatCannotBeFoundHasNoConfiguration() {
        assertEquals(Optional.empty(), TestConfiguration.of("com.acme.Missing", loader));
    }

    @Test
    void aJvmLaunchKeyIsRefusedWithTheWayOut() {
        List<String> logging = List.of("greeting=hi", "java.util.logging.config.file=x");
        List<String> jdk = List.of("jdk.x=1");
        List<String> sun = List.of("sun.y=1");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> TestConfiguration.checkInProcess(logging));

        assertEquals("java.util.logging.config.file acts when a JVM starts: @VidocqTest runs in the test JVM."
                + " Use @VidocqIntegrationTest(properties) for it.", refused.getMessage());
        assertThrows(IllegalArgumentException.class, () -> TestConfiguration.checkInProcess(jdk));
        assertThrows(IllegalArgumentException.class, () -> TestConfiguration.checkInProcess(sun));
    }

    @Test
    void anApplicationKeyIsAccepted() {
        TestConfiguration.checkInProcess(List.of("greeting=hi", "javax.not.a.jvm.key=1"));
        assertTrue(true);
    }

    @Test
    void thePropertiesBecomeAMap() {
        assertEquals(java.util.Map.of("a", "1", "b", "x=y"),
                new TestConfiguration(List.of("a=1", "b=x=y")).asMap());
    }

    @Test
    void aComposedAnnotationGivesItsConfiguration() {
        assertEquals(Optional.of(new TestConfiguration(List.of("composed=1"))),
                TestConfiguration.of(ComposedFixture.class.getName(), loader));
    }

    @Test
    void theSpacesAroundTheEqualSignAreNotPartOfTheKeyNorTheValue() {
        assertEquals(java.util.Map.of("acme.greeting", "Hi"),
                new TestConfiguration(List.of("acme.greeting = Hi")).asMap());
    }
}
