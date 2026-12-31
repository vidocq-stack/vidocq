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
package io.vidocq.jakartaee.vauban.indexer.codegen;

import io.vidocq.jakartaee.vauban.indexer.model.ClassInfo;
import io.vidocq.jakartaee.vauban.indexer.model.ClassInfo.ClassKind;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.MethodInfo;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ComponentCollector#collect} keeps every package that holds a bean, whether or not the provider has anything to
 * write in source for it (vauban#694): the container builds a bean with a private constructor through the lookup the
 * provider of its package grants, so that package needs a provider.
 */
@DisplayName("ComponentCollector — a provider for every package that holds a bean")
class ComponentCollectorGrantOnlyTest {

    private static final int PUBLIC = 0x0001;
    private static final int PRIVATE = 0x0002;

    private static ProvidedClass bean(String fqn, int constructorFlags) {
        var constructor = new MethodInfo("<init>", new TypeInfo.VoidType(), List.of(), List.of(), constructorFlags,
                List.of());
        var classInfo = new ClassInfo(DotName.of(fqn), DotName.of("java.lang.Object"), List.of(), PUBLIC,
                List.of(), List.of(constructor), List.of(), ClassKind.CLASS);
        return new ProvidedClass(fqn, classInfo, true);
    }

    @Test
    @DisplayName("a package whose only bean has a private constructor is kept, with nothing in it")
    void aLonePrivateConstructorBeanKeepsItsPackage() {
        var packages = ComponentCollector.collect(List.of(bean("app.lone.Lone", PRIVATE)), new ArrayList<>());

        assertEquals(1, packages.size());
        var lone = packages.getFirst();
        assertEquals("app.lone", lone.packageName());
        assertTrue(lone.components().isEmpty());
        assertTrue(lone.fields().isEmpty());
        assertTrue(lone.methods().isEmpty());
    }

    @Test
    @DisplayName("a package that already had components is the same with a private-constructor bean beside them")
    void aPackageWithComponentsIsUnchanged() {
        var visible = bean("app.mixed.Visible", PUBLIC);
        var packages = ComponentCollector.collect(
                List.of(bean("app.mixed.Hidden", PRIVATE), visible, bean("app.lone.Lone", PRIVATE)), new ArrayList<>());
        var alone = ComponentCollector.collect(List.of(visible), new ArrayList<>());

        assertEquals(List.of("app.lone", "app.mixed"), packages.stream().map(PackageProvider::packageName).toList());
        assertEquals(alone.getFirst(), packages.get(1));
    }

    @Test
    @DisplayName("no bean, no package")
    void noBeanNoPackage() {
        assertTrue(ComponentCollector.collect(List.of(), new ArrayList<>()).isEmpty());
    }
}
