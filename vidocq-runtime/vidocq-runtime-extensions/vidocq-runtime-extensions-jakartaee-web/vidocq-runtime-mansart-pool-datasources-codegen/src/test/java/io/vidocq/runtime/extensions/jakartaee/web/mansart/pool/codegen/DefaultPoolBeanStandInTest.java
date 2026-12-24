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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The stand-in the build reads must look like the bean the pool extension adds at start. */
class DefaultPoolBeanStandInTest {

    @Test
    void looksLikeTheHolderOfTheDefaultPool() throws ClassNotFoundException {
        // By name: the module of this bundle does not read the pool extension, which only the tests have.
        Class<?> holder = Class.forName("io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.MansartPoolHolder");
        Class<?> standIn = DefaultPoolBeanStandIn.class;

        assertEquals(annotations(holder), annotations(standIn), "scope and qualifiers");
        assertEquals(List.of(holder.getInterfaces()), List.of(standIn.getInterfaces()), "bean types it names itself");
        assertEquals(holder.getSuperclass(), standIn.getSuperclass());
        assertEquals(Modifier.isPublic(holder.getModifiers()), Modifier.isPublic(standIn.getModifiers()));
        assertEquals(Modifier.isFinal(holder.getModifiers()), Modifier.isFinal(standIn.getModifiers()));
        assertEquals(Modifier.isAbstract(holder.getModifiers()), Modifier.isAbstract(standIn.getModifiers()));
    }

    @Test
    void isListedForTheProcessorOfVauban() throws IOException {
        URL list = DefaultPoolBeanStandInTest.class.getClassLoader().getResource("META-INF/vauban-beans.list");
        assertNotNull(list, "the bundle must ship META-INF/vauban-beans.list");
        try (var in = list.openStream()) {
            List<String> beans = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
            assertEquals(List.of(DefaultPoolBeanStandIn.class.getName()), beans);
        }
    }

    @Test
    void servesNothingAtRunTime() {
        var standIn = new DefaultPoolBeanStandIn();

        assertAll(
                () -> assertThrows(UnsupportedOperationException.class, standIn::getConnection),
                () -> assertThrows(UnsupportedOperationException.class, () -> standIn.getConnection("sa", "")),
                () -> assertThrows(UnsupportedOperationException.class, standIn::getLogWriter),
                () -> assertThrows(UnsupportedOperationException.class, () -> standIn.setLogWriter(null)),
                () -> assertThrows(UnsupportedOperationException.class, () -> standIn.setLoginTimeout(1)),
                () -> assertThrows(UnsupportedOperationException.class, standIn::getLoginTimeout),
                () -> assertThrows(UnsupportedOperationException.class, standIn::getParentLogger),
                () -> assertThrows(UnsupportedOperationException.class, () -> standIn.unwrap(Object.class)),
                () -> assertThrows(UnsupportedOperationException.class, () -> standIn.isWrapperFor(Object.class)));
    }

    private static Set<Class<? extends Annotation>> annotations(Class<?> type) {
        return Arrays.stream(type.getAnnotations()).map(Annotation::annotationType).collect(Collectors.toSet());
    }
}
