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

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The lexical reading of a Java source for the migration analysis (Vidocq/vidocq#1402). */
class JavaUsesTest {

    private static List<String> imports(String source) {
        return JavaUses.scan(source).imports().stream()
                .map(i -> i.line() + " " + i.name() + (i.wildcard() ? ".*" : "")).toList();
    }

    private static List<String> annotations(String source) {
        return JavaUses.scan(source).annotations().stream().map(a -> a.line() + " @" + a.name()).toList();
    }

    @Test
    void importsHaveTheirLineAndWildcardsAreFlagged() {
        assertEquals(List.of("3 org.springframework.stereotype.Service", "4 org.hibernate.*",
                "5 org.x.Util.helper"), imports("""
                package a.b;

                import org.springframework.stereotype.Service;
                import org.hibernate.*;
                import static org.x.Util.helper;

                class C {}
                """));
    }

    @Test
    void aSpaceOrACommentInsideAnImportChangesNothing() {
        assertEquals(List.of("1 a.b.C"), imports("import /* x */ a . b . C ;\n"));
    }

    @Test
    void commentsAreSkipped() {
        String source = """
                // import a.Line;
                /* import a.Block;
                   @Hidden
                */
                import a.Real;
                /** @Doc and import a.Doc; */
                class C {}
                """;
        assertEquals(List.of("5 a.Real"), imports(source));
        assertEquals(List.of(), annotations(source));
    }

    @Test
    void stringsAndCharsAreSkipped() {
        String source = """
                class C {
                    String a = "@InString and import a.B;";
                    String b = "an \\" quote @Escaped";
                    char c = '"';
                    @Real String d = "x";
                    char e = '\\'';
                    @AfterChar String f;
                }
                """;
        assertEquals(List.of("5 @Real", "7 @AfterChar"), annotations(source));
        assertEquals(List.of(), imports(source));
    }

    @Test
    void textBlocksAreSkipped() {
        String source = """
                class C {
                    String t = \"\"\"
                        @InTextBlock "quoted" \\\"\"\" still inside
                        import a.Hidden;
                        \"\"\";
                    @After int x;
                }
                """;
        assertEquals(List.of("6 @After"), annotations(source));
        assertEquals(List.of(), imports(source));
    }

    @Test
    void annotationsMayBeQualifiedHaveArgumentsAndNest() {
        assertEquals(List.of("1 @org.springframework.stereotype.Component", "2 @Outer.Inner", "3 @Outer",
                "3 @Nested"), annotations("""
                @org.springframework.stereotype.Component class A {}
                @Outer.Inner(x = 1) class B {}
                @Outer(value = @Nested) class C {}
                """));
    }

    @Test
    void anAnnotationTypeDeclarationIsNotAnAnnotationUse() {
        assertEquals(List.of("2 @Real"), annotations("@interface Mine {}\n@Real class C {}\n"));
        assertEquals(List.of(), annotations("public @interface Mine {}\n"));
    }

    @Test
    void anAtSignInAnEmailOrAnOperatorIsNotAnAnnotation() {
        assertEquals(List.of(), annotations("class C { String m = \"me@example.com\"; }\n"));
    }

    @Test
    void anUnterminatedStringOrCommentDoesNotThrow() {
        assertEquals(List.of("1 a.B"), imports("import a.B;\nclass C { String s = \"never closed\n"));
        assertEquals(List.of("1 a.B"), imports("import a.B;\n/* never closed\n"));
        assertEquals(List.of(), imports("\"\"\"\nnever closed\n"));
    }

    @Test
    void aSimpleNameResolvesThroughASingleImportThenThroughWildcards() {
        JavaUses.Result uses = JavaUses.scan("""
                import org.springframework.stereotype.Service;
                import org.springframework.web.bind.annotation.*;
                import org.other.*;
                """);
        assertEquals(List.of("org.springframework.stereotype.Service"), uses.candidates("Service"));
        assertEquals(List.of("org.springframework.web.bind.annotation.RestController", "org.other.RestController"),
                uses.candidates("RestController"));
    }

    @Test
    void aQualifiedNameResolvesAsItIsOrThroughItsFirstName() {
        JavaUses.Result uses = JavaUses.scan("import org.x.Outer;\n");
        assertEquals(List.of("jakarta.ejb.Stateless"), uses.candidates("jakarta.ejb.Stateless"));
        assertEquals(List.of("org.x.Outer.Inner"), uses.candidates("Outer.Inner"));
    }

    @Test
    void aSimpleNameNothingImportsHasNoCandidate() {
        assertEquals(List.of(), JavaUses.scan("class C {}\n").candidates("Override"));
    }
}
