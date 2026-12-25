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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.cdi.vauban.HuygensBindingLiteral;
import io.vidocq.huygens.cdi.vauban.HuygensDefinitions;
import io.vidocq.huygens.cdi.vauban.HuygensDefinitionsCreator;
import io.vidocq.vauban.naming.Binder;
import io.vidocq.vauban.naming.JndiTarget;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The names DefinitionNames binds, and the resolvability rule. */
class DefinitionNamesTest {

    /** Records what is bound. */
    private static final class Recorder implements Binder {
        final Map<String, JndiTarget> bound = new LinkedHashMap<>();

        @Override
        public Binder bind(String name, JndiTarget target) {
            bound.put(name, target);
            return this;
        }
    }

    private static HuygensDefinitions.Definition definition(String name, String kind, List<String> qualifiers) {
        return new HuygensDefinitions.Definition(name, kind, qualifiers);
    }

    @Test
    void aJndiOnlyDefinitionIsBoundThroughItsInternalBinding() {
        var recorder = new Recorder();
        var definitions = List.of(definition("java:module/concurrent/JndiOnlyExecutor",
                HuygensDefinitionsCreator.EXECUTOR, List.of()));

        new DefinitionNames(definitions, bean -> true, new QualifierInstances()).bind(recorder);

        var target = (JndiTarget.Bean) recorder.bound.get("java:module/concurrent/JndiOnlyExecutor");
        assertEquals(ManagedExecutorService.class, target.type());
        assertEquals(Set.of(new HuygensBindingLiteral("java:module/concurrent/JndiOnlyExecutor")),
                target.qualifiers(), "the internal binding of the definition's name");
    }

    @Test
    void aQualifiedDefinitionIsBoundThroughItsQualifiers() {
        var recorder = new Recorder();
        var definitions = List.of(definition("java:module/concurrent/QualifiedExecutor",
                HuygensDefinitionsCreator.EXECUTOR, List.of(TestQualifier.class.getName())));

        new DefinitionNames(definitions, bean -> true, new QualifierInstances()).bind(recorder);

        var target = (JndiTarget.Bean) recorder.bound.get("java:module/concurrent/QualifiedExecutor");
        assertEquals(ManagedExecutorService.class, target.type());
        assertEquals(1, target.qualifiers().size());
        assertEquals(TestQualifier.class, target.qualifiers().iterator().next().annotationType(),
                "the qualifier instance the container's factory built");
    }

    @Test
    void aRelativeNameIsBoundUnderTheEnvironment() {
        var recorder = new Recorder();
        var definitions = List.of(definition("concurrent/Relative", HuygensDefinitionsCreator.EXECUTOR, List.of()));

        new DefinitionNames(definitions, bean -> true, new QualifierInstances()).bind(recorder);

        assertTrue(recorder.bound.containsKey("java:comp/env/concurrent/Relative"),
                "a name that does not start with java: goes under java:comp/env/");
    }

    @Test
    void nothingIsBoundWhenTheTargetBeanDoesNotResolve() {
        var recorder = new Recorder();
        var definitions = List.of(definition("java:module/concurrent/JndiOnlyExecutor",
                HuygensDefinitionsCreator.EXECUTOR, List.of()));

        new DefinitionNames(definitions, bean -> false, new QualifierInstances()).bind(recorder);

        assertTrue(recorder.bound.isEmpty(), "an unresolvable target declares nothing that fails the start");
    }
}
