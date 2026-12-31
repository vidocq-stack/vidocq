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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.processor.apt.ProcessorCompiler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BUG-20261222-40: the record of the indexed types reads nothing it cannot, and a failed write warns. */
@DisplayName("BUG-20261222-40: the record of the indexed types")
class IndexedTypesRecordTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("a class output that is no directory holds no record and no class file")
    void noClassOutput() {
        assertEquals(List.of(), IndexedTypesRecord.read(null));
        assertFalse(IndexedTypesRecord.hasClassFile(null, "app.Greeter"));
    }

    @Test
    @DisplayName("a record lists its names, comments and blank lines left out; a missing one lists nothing")
    void readsItsNames() throws IOException {
        assertEquals(List.of(), IndexedTypesRecord.read(tmp));
        var file = tmp.resolve(IndexedTypesRecord.PATH);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "# header\napp.Greeter\n\napp.Outer$Inner\n");

        assertEquals(List.of("app.Greeter", "app.Outer$Inner"), IndexedTypesRecord.read(tmp));
    }

    /**
     * A directory where the record should be fails its reading for any user, root included: file permissions would
     * not, root reads a file it may not.
     */
    @Test
    @DisplayName("an unreadable record lists nothing: the compilation reads its sources only")
    void anUnreadableRecordListsNothing() throws IOException {
        var unreadable = Files.createDirectories(tmp.resolve(IndexedTypesRecord.PATH));
        Files.writeString(unreadable.resolve("app.Greeter"), "app.Greeter\n");

        assertEquals(List.of(), IndexedTypesRecord.read(tmp));
    }

    @Test
    @DisplayName("a class file is found by the binary name of its type, a member's included")
    void findsClassFiles() throws IOException {
        Files.createDirectories(tmp.resolve("app"));
        Files.write(tmp.resolve("app/Outer$Inner.class"), new byte[] {1});

        assertTrue(IndexedTypesRecord.hasClassFile(tmp, "app.Outer$Inner"));
        assertFalse(IndexedTypesRecord.hasClassFile(tmp, "app.Outer"));
    }

    @Test
    @DisplayName("a record the compiler refuses to write is a warning, not a failed compilation")
    void aFailedWriteWarns() throws IOException {
        var result = ProcessorCompiler.compile(tmp, Map.of("app/Greeter.java", "package app; public class Greeter {}"),
                List.of(), new TwiceWriter());

        assertTrue(result.success(), result.messages()::toString);
        assertTrue(result.messages().stream().anyMatch(message -> message.startsWith("WARNING")
                && message.contains("Failed to write " + IndexedTypesRecord.PATH)), result.messages()::toString);
    }

    /** Writes the record twice in its first round: javac refuses to open the same resource again. */
    private static final class TwiceWriter extends AbstractProcessor {

        private boolean done;

        @Override
        public Set<String> getSupportedAnnotationTypes() {
            return Set.of("*");
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latestSupported();
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            if (!done) {
                done = true;
                IndexedTypesRecord.write(processingEnv, List.of("app.Greeter"));
                IndexedTypesRecord.write(processingEnv, List.of("app.Greeter"));
            }
            return false;
        }
    }
}
