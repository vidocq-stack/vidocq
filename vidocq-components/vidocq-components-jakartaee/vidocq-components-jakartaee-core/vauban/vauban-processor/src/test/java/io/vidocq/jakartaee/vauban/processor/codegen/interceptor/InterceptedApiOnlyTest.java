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
package io.vidocq.jakartaee.vauban.processor.codegen.interceptor;

import io.vidocq.jakartaee.vauban.core.interceptor.CtorShape;
import io.vidocq.jakartaee.vauban.core.interceptor.InterceptedShape;
import io.vidocq.jakartaee.vauban.core.interceptor.MethodShape;
import io.vidocq.jakartaee.vauban.core.interceptor.TypeRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code $$Intercepted} subclass the processor writes into the bean's module compiles there against Vauban's API
 * alone: the bean's module reads {@code io.vidocq.jakartaee.vauban.api}, never the container's implementation (Vidocq/vidocq#1175,
 * #1241). The subclass is compiled in-process in a module that requires {@code io.vidocq.jakartaee.vauban.api} and the Jakarta
 * APIs only.
 */
@DisplayName("$$Intercepted — compiles in a module that reads Vauban's API alone")
class InterceptedApiOnlyTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("names no type of io.vidocq.jakartaee.vauban.core")
    void namesNoContainerType() {
        assertFalse(render().contains("io.vidocq.jakartaee.vauban.core"), render());
    }

    @Test
    @DisplayName("compiles in a module that requires io.vidocq.jakartaee.vauban.api and no Vauban module else")
    void compilesAgainstTheApiAlone() throws Exception {
        write("m.bean/module-info.java", "module m.bean { requires io.vidocq.jakartaee.vauban.api; exports p; }");
        write("m.bean/p/Bean.java", """
                package p;
                public class Bean {
                    public String greet(String name) { return "hello " + name; }
                    public void ping() { }
                }
                """);
        write("m.bean/p/Bean$$Intercepted.java", render());

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        boolean compiled;
        try (var fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            fm.setLocationFromPaths(StandardLocation.MODULE_SOURCE_PATH, List.of(tmp));
            fm.setLocationFromPaths(StandardLocation.MODULE_PATH, apiModulePath());
            fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(Files.createDirectories(tmp.resolve("out"))));
            var units = fm.getJavaFileObjectsFromPaths(sources());
            compiled = compiler.getTask(null, fm, diagnostics, List.of("--release", "25", "-proc:none"), null, units)
                    .call();
        }
        assertTrue(compiled, diagnostics.getDiagnostics().stream().map(d -> d.getKind() + ": " + d.getMessage(null))
                .collect(Collectors.joining("\n")));
    }

    /** A subclass with a method that takes an argument and one that takes none, the two shapes of a call. */
    private static String render() {
        var greet = new MethodShape("greet", TypeRef.ofReference("java.lang.String"),
                List.of(TypeRef.ofReference("java.lang.String")));
        var ping = new MethodShape("ping", TypeRef.ofVoid(), List.of());
        return InterceptedSourceRenderer.render(
                new InterceptedShape("p.Bean", List.of(new CtorShape(List.of())), List.of(greet, ping))).source();
    }

    /** Vauban's API and the Jakarta APIs it re-exports, as the jars or folders this test runs from. */
    private static List<Path> apiModulePath() throws URISyntaxException {
        Set<Path> path = new LinkedHashSet<>();
        for (Class<?> type : List.of(io.vidocq.jakartaee.vauban.api.VaubanComponentProvider.class,
                jakarta.enterprise.context.spi.CreationalContext.class, jakarta.enterprise.lang.model.AnnotationInfo.class,
                jakarta.inject.Inject.class, jakarta.interceptor.Interceptor.class, jakarta.annotation.Priority.class)) {
            path.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()));
        }
        return List.copyOf(path);
    }

    private void write(String relative, String content) throws Exception {
        var file = tmp.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private List<Path> sources() throws Exception {
        try (Stream<Path> files = Files.walk(tmp)) {
            return files.filter(f -> f.toString().endsWith(".java")).sorted().toList();
        }
    }
}
