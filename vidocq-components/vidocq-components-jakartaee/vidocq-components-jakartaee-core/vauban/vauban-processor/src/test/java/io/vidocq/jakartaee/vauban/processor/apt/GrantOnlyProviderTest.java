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
package io.vidocq.jakartaee.vauban.processor.apt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every package that holds a managed bean gets a {@code _VaubanComponents}, even when the provider has nothing to write
 * in source for it (vauban#694). The container builds a bean whose constructor is private through the lookup its
 * package's provider grants; a package without a provider gets none, and the bean fails at first use unless the
 * application opens the package. A package whose beans all have private constructors has no component, field or method
 * to write, so it used to get no provider at all.
 */
@DisplayName("A provider for every package that holds a managed bean")
class GrantOnlyProviderTest {

    private static final String SERVICE = "classes/META-INF/services/io.vidocq.jakartaee.vauban.api.VaubanComponentProvider";

    private static Path provider(Path dir, String pkgPath) {
        return dir.resolve("generated").resolve(pkgPath).resolve("_VaubanComponents.java");
    }

    @Test
    @DisplayName("a package whose only bean has a private constructor gets a provider")
    void aLonePrivateConstructorBean(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of("app/lone/Lone.java", """
                package app.lone;

                @jakarta.enterprise.context.Dependent
                public class Lone {
                    private Lone() {
                    }
                }
                """));

        assertTrue(result.success(), result.messages().toString());
        assertTrue(Files.exists(provider(dir, "app/lone")), result.messages().toString());
        assertTrue(result.mentions("[Vauban] Generated app.lone._VaubanComponents (0 component(s), 0 field(s), "
                + "0 method(s))"), result.messages().toString());
        assertTrue(Files.readAllLines(dir.resolve(SERVICE)).contains("app.lone._VaubanComponents"));
    }

    @Test
    @DisplayName("so does a package whose only beans are private nested classes and a private @Inject constructor")
    void privateNestedAndInjectConstructors(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of(
                "app/nested/Holder.java", """
                        package app.nested;

                        public final class Holder {
                            @jakarta.enterprise.context.Dependent
                            private static class Implicit {
                            }

                            @jakarta.enterprise.context.Dependent
                            private record Greeting(app.dep.Dep dep) {
                                @jakarta.inject.Inject
                                private Greeting {
                                }
                            }
                        }
                        """,
                "app/injected/Injected.java", """
                        package app.injected;

                        @jakarta.enterprise.context.Dependent
                        public class Injected {
                            @jakarta.inject.Inject
                            private Injected(app.dep.Dep dep) {
                            }
                        }
                        """,
                "app/dep/Dep.java", """
                        package app.dep;

                        @jakarta.enterprise.context.ApplicationScoped
                        public class Dep {
                        }
                        """));

        assertTrue(result.success(), result.messages().toString());
        assertTrue(Files.exists(provider(dir, "app/nested")), result.messages().toString());
        assertTrue(Files.exists(provider(dir, "app/injected")), result.messages().toString());
    }

    @Test
    @DisplayName("a package without a managed bean gets none")
    void noBeanNoProvider(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of(
                "app/plain/Plain.java", """
                        package app.plain;

                        public class Plain {
                            private Plain() {
                            }
                        }
                        """,
                "app/beans/Greeter.java", """
                        package app.beans;

                        @jakarta.enterprise.context.ApplicationScoped
                        public class Greeter {
                        }
                        """));

        assertTrue(result.success(), result.messages().toString());
        assertFalse(Files.exists(provider(dir, "app/plain")), result.messages().toString());
        assertTrue(Files.exists(provider(dir, "app/beans")));
    }

    @Test
    @DisplayName("the provider of a package that already had one is unchanged by a private-constructor bean beside it")
    void otherPackagesAreUnchanged(@TempDir Path withPrivate, @TempDir Path without) throws IOException {
        var visible = """
                package app.mixed;

                @jakarta.enterprise.context.ApplicationScoped
                public class Visible {
                    @jakarta.inject.Inject
                    jakarta.enterprise.inject.Instance<String> texts;
                }
                """;
        var hidden = """
                package app.mixed;

                @jakarta.enterprise.context.Dependent
                public class Hidden {
                    private Hidden() {
                    }
                }
                """;
        var both = ProcessorCompiler.compile(withPrivate, Map.of("app/mixed/Visible.java", visible,
                "app/mixed/Hidden.java", hidden));
        var alone = ProcessorCompiler.compile(without, Map.of("app/mixed/Visible.java", visible));

        assertTrue(both.success(), both.messages().toString());
        assertTrue(alone.success(), alone.messages().toString());
        var source = Files.readString(provider(without, "app/mixed"));
        assertTrue(source.contains("new app.mixed.Visible()"), source);
        assertEquals(source, Files.readString(provider(withPrivate, "app/mixed")));
    }
}
