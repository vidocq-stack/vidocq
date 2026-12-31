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
package io.vidocq.jakartaee.vauban.processor;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import javax.annotation.processing.ProcessingEnvironment;
import javax.tools.Diagnostic;
import javax.tools.StandardLocation;

/**
 * The types of its own compilation the processor read, recorded in the class output for the next compilation into
 * that output (BUG-20261222-40).
 *
 * <p>An incremental build compiles the changed files only and reads the others from the class output: Eclipse's
 * builder (JDT APT, also behind VS Code's Java extension) does it on every save. Every file the processor writes for
 * the whole module, its {@code vauban-beans.list}, its {@code _VaubanComponents} or its weave plan, came from the
 * changed files alone, and the other beans vanished until a clean build. The record lists the types the previous
 * compilation indexed, so the next one reads again those it does not recompile, from their class files.
 *
 * <p>A full build is unchanged: it compiles every type the record lists, and the build tools delete the previous
 * output before they compile a module again (Maven removes the files its previous compilation created).
 */
final class IndexedTypesRecord {

    /** Where the record lies in the class output. */
    static final String PATH = "META-INF/vauban/indexed-types.list";

    private IndexedTypesRecord() {
    }

    /**
     * The binary names the record in {@code classOutput} lists; empty when there is none, it cannot be read (a
     * directory in its place among them), or the class output is no directory ({@code null}).
     */
    static List<String> read(Path classOutput) {
        if (classOutput == null) {
            return List.of();
        }
        try (var in = Files.newInputStream(classOutput.resolve(PATH))) {
            return ProcessorPathArchives.listedNames(in);
        } catch (IOException _) {
            // A missing or unreadable record lists nothing: the compilation reads its own sources only, as before.
            return List.of();
        }
    }

    /**
     * Whether {@code classOutput} holds the class file of the type whose binary name is {@code binaryName}; never
     * when the class output is no directory ({@code null}).
     */
    static boolean hasClassFile(Path classOutput, String binaryName) {
        return classOutput != null && Files.isRegularFile(classOutput.resolve(binaryName.replace('.', '/') + ".class"));
    }

    /** Writes the record of {@code binaryNames}, sorted, into the class output of {@code env}. */
    static void write(ProcessingEnvironment env, Collection<String> binaryNames) {
        try {
            var resource = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", PATH);
            try (var writer = new PrintWriter(resource.openOutputStream(), false, StandardCharsets.UTF_8)) {
                writer.println("# Vauban indexed types — generated at compile time by APT, read by the next"
                        + " compilation into this output");
                binaryNames.stream().sorted().distinct().forEach(writer::println);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.WARNING, "[Vauban] Failed to write " + PATH + ": "
                    + e.getMessage() + ". An incremental build into this output may lose the beans it does not"
                    + " recompile.");
        }
    }
}
