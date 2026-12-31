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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import io.vidocq.jakartaee.champollion.jsonb.internal.JsonbNestingLimitsTest.OptLink;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.vidocq.jakartaee.champollion.jsonb.internal.JsonbNestingLimitsTest.LIMIT;
import static io.vidocq.jakartaee.champollion.jsonb.internal.JsonbNestingLimitsTest.chain;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * BUG-20261206-109: a document nested too deep is refused at the deepest point of the readers above the parser, with
 * little stack left. An {@code invokedynamic} linked there for the first time, the string concatenation of the error
 * message, could overflow in its bootstrap; the JVM then fails that call site for good, and every later parse error
 * threw a {@code BootstrapMethodError} instead of a {@code JsonParsingException}. The test runs in a JVM of its own
 * (a surefire execution of its own, with a stack of a megabyte), so that the first parse error of the JVM is the one
 * it raises at the bottom of the stack.
 *
 * <p>Whether the bootstrap overflows in a way the JVM remembers depends on how much of the JDK code it runs is still
 * cold, so the sweep does not reproduce it on every run: the scan of the class files is the check that always
 * holds.</p>
 */
class FirstParseErrorOnADeepStackTest {

    /** Calls {@code work} {@code frames} calls down. */
    private static Object padded(int frames, Supplier<Object> work) {
        return frames == 0 ? work.get() : padded(frames - 1, work);
    }

    /**
     * What {@code work} gives or throws, {@code frames} calls down a virtual thread, as a request runs: its stack is
     * bounded by {@code -Xss}, a megabyte in the surefire execution of this test.
     */
    private static Object onVirtualThread(int frames, Supplier<Object> work) throws InterruptedException {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            return executor.submit(() -> padded(frames, work)).get();
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    private static Object refusedAt(Jsonb jsonb, int frames) throws InterruptedException {
        String deep = chain(LIMIT + 1);
        return onVirtualThread(frames, () -> jsonb.fromJson(deep, OptLink.class));
    }

    private static boolean readsAtTheLimit(Jsonb jsonb, int frames) throws InterruptedException {
        String atLimit = chain(LIMIT);
        return onVirtualThread(frames, () -> jsonb.fromJson(atLimit, OptLink.class)) instanceof OptLink;
    }

    /**
     * The most padding frames under which a document at the limit is still read, found without raising any parse
     * error: a refusal one level deeper, a little further down, runs out of stack right where it is raised.
     */
    private static int deepestPadding(Jsonb jsonb) throws InterruptedException {
        int reads = 0;
        int overflows = 1 << 20;
        assertTrue(!readsAtTheLimit(jsonb, overflows), "a million frames fit a stack of 1 MB");
        while (overflows - reads > 1) {
            int middle = (reads + overflows) >>> 1;
            if (readsAtTheLimit(jsonb, middle)) reads = middle;
            else overflows = middle;
        }
        return reads;
    }

    /** An overflow, given by the safety net of {@code Jsonb} or before {@code fromJson}, or the parser's refusal. */
    private static boolean overflowOrRefusal(Object outcome) {
        return outcome instanceof StackOverflowError
                || (outcome instanceof JsonbException e && e.getCause() instanceof StackOverflowError)
                || outcome instanceof JsonParsingException;
    }

    @Test
    void aRefusalAtTheBottomOfTheStackLeavesTheNextParseErrorsIntact() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            // The reading path is linked, as it is in an application that ran: only the error path is not.
            assertEquals(1, jsonb.fromJson(chain(LIMIT), OptLink.class).v());

            // Twice: the second search runs on compiled frames, whose size no longer changes.
            deepestPadding(jsonb);
            int edge = deepestPadding(jsonb);

            // From a padding that overflows before the parser refuses, down to one where it refuses with stack to
            // spare, one frame at a time: on the way, the first refusal of the JVM is raised with no stack left.
            int refusals = 0;
            for (int frames = edge + 256; frames >= Math.max(0, edge - 1024); frames--) {
                int padding = frames;
                Object outcome = refusedAt(jsonb, padding);
                assertTrue(overflowOrRefusal(outcome), () -> "unexpected " + outcome + " under " + padding + " frames");
                if (outcome instanceof JsonParsingException) refusals++;
            }
            assertTrue(refusals > 0, "the sweep never reached the refusal");

            // Afterwards, with all the stack: the refusal and a syntax error are parse errors still.
            assertInstanceOf(JsonParsingException.class, refusedAt(jsonb, 0));
            var syntax = assertThrows(JsonParsingException.class, () -> jsonb.fromJson("{\"a\" 1}", Map.class));
            assertTrue(syntax.getMessage().contains("Expected ':'"), syntax::getMessage);
        }
    }

    /**
     * The cause, at its root: no class of the JSON-P or JSON-B implementation concatenates strings with an
     * {@code invokedynamic} (both modules are compiled with {@code -XDstringConcat=inline}).
     */
    @Test
    void noClassOfTheParserOrOfJsonbLinksAStringConcatenationAtRunTime() throws IOException, URISyntaxException {
        List<String> linking = new ArrayList<>();
        for (Class<?> anchor : List.of(io.vidocq.jakartaee.champollion.jsonp.internal.ChampollionJsonParser.class,
                ChampollionJsonb.class)) {
            Path location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isDirectory(location)) {
                scan(location, linking);
            } else {
                try (FileSystem jar = FileSystems.newFileSystem(location)) {
                    scan(jar.getPath("/"), linking);
                }
            }
        }
        if (!linking.isEmpty()) fail("string concatenation by invokedynamic in " + linking);
    }

    private static void scan(Path root, List<String> linking) throws IOException {
        List<Path> classes;
        try (Stream<Path> files = Files.walk(root)) {
            classes = files.filter(f -> f.toString().endsWith(".class")).toList();
        }
        assertTrue(classes.size() > 10, () -> "no classes under " + root);
        for (Path file : classes) {
            var model = ClassFile.of().parse(Files.readAllBytes(file));
            for (var entry : model.constantPool()) {
                if (entry instanceof MethodHandleEntry handle && handle.reference().owner().asInternalName()
                        .equals("java/lang/invoke/StringConcatFactory")) {
                    linking.add(model.thisClass().asInternalName());
                    break;
                }
            }
        }
    }
}
