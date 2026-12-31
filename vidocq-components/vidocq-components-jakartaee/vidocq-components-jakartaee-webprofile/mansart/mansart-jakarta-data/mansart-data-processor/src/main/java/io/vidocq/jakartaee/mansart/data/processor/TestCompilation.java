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
package io.vidocq.jakartaee.mansart.data.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.TypeElement;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tells a compilation of test sources from one of the main sources (BUG-20261222-30). Maven and Eclipse compile a
 * module's tests apart, the main classes on their path: a test compilation that wrote a class of the name the main one
 * has hid it when the tests ran, and Eclipse refuses it as already defined. A compilation compiles tests when the class
 * it is about to write already exists as a class file outside its own output: in the main output, which Maven puts on
 * the class path. Eclipse's compiler gives no file for a class read from a folder; the main output of the build tools'
 * layout ({@code test-classes} next to {@code classes}, Gradle's {@code classes/java/test} next to
 * {@code classes/java/main}) must then hold it.
 */
final class TestCompilation {

    private final ProcessingEnvironment env;

    TestCompilation(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Whether the class named {@code qualifiedName} belongs to the main compilation this one compiles tests for. */
    boolean holdsMain(String qualifiedName) {
        TypeElement found = env.getElementUtils().getTypeElement(qualifiedName);
        if (found == null) {
            return false;
        }
        Path output = output();
        JavaFileObject file;
        try {
            file = env.getElementUtils().getFileObjectOf(found);
        } catch (RuntimeException _) {
            file = null; // Eclipse, for a class read from a jar
        }
        if (file == null) {
            Path main = output == null ? null : mainOf(output);
            return main != null && Files.isRegularFile(main.resolve(qualifiedName.replace('.', '/') + ".class"));
        }
        Path at = file.getKind() == JavaFileObject.Kind.CLASS ? real(file) : null;
        return at != null && output != null && !at.startsWith(output);
    }

    /** The main output next to a test output, or {@code null} when the layout is none the build tools use. */
    private static Path mainOf(Path testOutput) {
        Path parent = testOutput.getParent();
        if (parent == null) {
            return null;
        }
        if (testOutput.endsWith("test-classes")) {
            return parent.resolve("classes");
        }
        return testOutput.endsWith(Path.of("classes", "java", "test")) ? parent.resolve("main") : null;
    }

    private Path output() {
        try {
            var probe = env.getFiler().getResource(StandardLocation.CLASS_OUTPUT, "", "mansart-round-probe");
            return real(Path.of(probe.toUri()).getParent());
        } catch (IOException | IllegalArgumentException | FileSystemNotFoundException _) {
            return null;
        }
    }

    private static Path real(JavaFileObject file) {
        try {
            return real(Path.of(file.toUri()));
        } catch (IllegalArgumentException | FileSystemNotFoundException _) {
            return null; // a class in a jar: a library's, not the main output's
        }
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException _) {
            return path.toAbsolutePath().normalize();
        }
    }
}
