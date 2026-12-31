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
package io.vidocq.jakartaee.vauban.maven.generate;

import static io.vidocq.jakartaee.vauban.maven.generate.GeneratorInputs.PROVIDER_SERVICE;
import static io.vidocq.jakartaee.vauban.maven.generate.GeneratorInputs.compiled;
import static io.vidocq.jakartaee.vauban.maven.generate.GeneratorInputs.copyPackage;
import static io.vidocq.jakartaee.vauban.maven.generate.GeneratorInputs.jar;
import static io.vidocq.jakartaee.vauban.maven.generate.GeneratorInputs.names;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.maven.generate.privateconstructor.alone.Lone;
import io.vidocq.jakartaee.vauban.maven.generate.privateconstructor.mixed.Hidden;
import io.vidocq.jakartaee.vauban.maven.generate.privateconstructor.mixed.Visible;
import io.vidocq.jakartaee.vauban.maven.generate.privateconstructor.nested.Holder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code vauban:generate} writes a {@code _VaubanComponents} for every package that holds a managed bean of the
 * project, as the annotation processor does (vauban#694): the container builds a bean with a private constructor
 * through the lookup the provider of its package grants, and a package whose beans give the provider nothing to
 * write in source used to get none.
 */
@DisplayName("VaubanGenerator — a provider for every package that holds a managed bean")
class GrantOnlyProviderGenerationTest {

    private static final String PROVIDER = "_VaubanComponents.class";

    @TempDir
    Path tmp;

    private Path generate(Class<?>... anchors) throws IOException {
        var classes = tmp.resolve("classes");
        for (var anchor : anchors) {
            copyPackage(anchor, classes);
        }
        var output = tmp.resolve("output");
        VaubanGenerator.generate(new VaubanGenerator.Config(List.of(), classes, output,
                GrantOnlyProviderGenerationTest.class.getClassLoader()));
        return output;
    }

    private static Path provider(Path output, Class<?> anchor) {
        return output.resolve(anchor.getPackageName().replace('.', '/')).resolve(PROVIDER);
    }

    @Test
    @DisplayName("a package whose only bean has a private constructor gets a provider, and is listed in the service file")
    void aLonePrivateConstructorBean() throws IOException {
        var output = generate(Lone.class);

        assertTrue(Files.isRegularFile(provider(output, Lone.class)));
        assertEquals(Lone.class.getPackageName() + "._VaubanComponents",
                Files.readString(output.resolve(PROVIDER_SERVICE), StandardCharsets.UTF_8).strip());
        assertFalse(names(provider(output, Lone.class)).contains(Lone.class.getName()),
                "the provider lists no entry for a private constructor");
    }

    @Test
    @DisplayName("so does a package whose only bean is a private nested class")
    void aLonePrivateNestedBean() throws IOException {
        var output = generate(Holder.class);

        assertTrue(Files.isRegularFile(provider(output, Holder.class)));
        assertEquals(Holder.class.getPackageName() + "._VaubanComponents",
                Files.readString(output.resolve(PROVIDER_SERVICE), StandardCharsets.UTF_8).strip());
    }

    @Test
    @DisplayName("a package that already had a provider lists the same entries")
    void aMixedPackageIsUnchanged() throws IOException {
        var output = generate(Visible.class);

        var names = names(provider(output, Visible.class));
        assertTrue(names.contains(Visible.class.getName()), names.toString());
        assertFalse(names.contains(Hidden.class.getName()), names.toString());
    }

    @Test
    @DisplayName("the providers of several packages come together in the service file")
    void severalPackages() throws IOException {
        var output = generate(Lone.class, Holder.class, Visible.class);

        assertEquals(List.of(
                        Lone.class.getPackageName() + "._VaubanComponents",
                        Visible.class.getPackageName() + "._VaubanComponents",
                        Holder.class.getPackageName() + "._VaubanComponents"),
                Files.readAllLines(output.resolve(PROVIDER_SERVICE)));
    }

    @Test
    @DisplayName("the providers written for a dependency's packages cover its private-constructor beans as well")
    void aDependencyPackage() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put(path(Lone.class), compiled(Lone.class));
        entries.put(path(Holder.class), compiled(Holder.class));
        entries.put(path(Holder.class).replace(".class", "$Hidden.class"), compiled(Holder.class.getDeclaredClasses()[0]));
        var lib = jar(tmp.resolve("deps.jar"), entries);
        var output = tmp.resolve("output");

        var result = VaubanGenerator.generate(new VaubanGenerator.Config(List.of(lib), null, output, null, true));

        assertEquals(List.of(Lone.class.getPackageName() + "._VaubanComponents",
                        Holder.class.getPackageName() + "._VaubanComponents"),
                result.generatedProviders());
    }

    private static String path(Class<?> type) {
        return type.getName().replace('.', '/') + ".class";
    }
}
