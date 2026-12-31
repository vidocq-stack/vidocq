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
package io.vidocq.jakartaee.peano.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import jakarta.el.ExpressionFactory;
import io.vidocq.jakartaee.peano.spi.AccessorProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaModuleBootstrapTest {
    /**
     * Upper bound of the child JVM: a guard against a hung child, not a performance
     * expectation. Idle, the child ends in one or two seconds; a parallel reactor build
     * ({@code -T 1C}) on a loaded machine can stretch it past 30 s while it still progresses.
     * Five minutes stops a real hang well before a CI job times out.
     */
    private static final long TIMEOUT_MINUTES = 5;

    @TempDir
    Path temporary;

    @Test
    void loadsAccessorTablesFromAnIndependentClosedConsumerModule() throws Exception {
        Path api = Path.of(ExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path core = Path.of(PeanoExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path spi = Path.of(AccessorProvider.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path source = temporary.resolve("accessor-source");
        copyResource("/accessor-bootstrap/module-info.java", source.resolve("module-info.java"));
        copyResource("/accessor-bootstrap/Main.java", source.resolve("Main.java"));
        copyResource("/accessor-bootstrap/PublicItem.java", source.resolve("PublicItem.java"));
        Path classes = temporary.resolve("accessor-classes");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin");
        assertEquals(0, run(javaBin.resolve("javac").toString(), "--module-path",
                String.join(File.pathSeparator, api.toString(), spi.toString()),
                "-d", classes.toString(), source.resolve("module-info.java").toString(),
                source.resolve("Main.java").toString(), source.resolve("PublicItem.java").toString()));
        assertEquals(0, run(javaBin.resolve("java").toString(), "--module-path",
                String.join(File.pathSeparator, api.toString(), spi.toString(), core.toString(), classes.toString()),
                "--module", "peano.accessorconsumer/io.vidocq.jakartaee.peano.accessorconsumer.Main"));
        assertTrue(Files.readString(temporary.resolve("process.log")).contains("PEANO_ACCESSORS_OK"));
    }

    @Test
    void discoversTheProviderFromAnIndependentNamedConsumer() throws Exception {
        Path api = Path.of(ExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path core = Path.of(PeanoExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path spi = Path.of(AccessorProvider.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path source = temporary.resolve("source");
        copyResource("/bootstrap/module-info.java", source.resolve("module-info.java"));
        copyResource("/bootstrap/io/vidocq/jakartaee/peano/bootstrap/Main.java", source.resolve("Main.java"));
        copyResource("/bootstrap/io/vidocq/jakartaee/peano/bootstrap/hidden/HiddenBean.java", source.resolve("HiddenBean.java"));
        copyResource("/bootstrap/io/vidocq/jakartaee/peano/bootstrap/exported/PublicRecord.java", source.resolve("PublicRecord.java"));
        Path classes = temporary.resolve("classes");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin");
        assertEquals(0, run(javaBin.resolve("javac").toString(), "--module-path", api.toString(),
                "-d", classes.toString(), source.resolve("module-info.java").toString(),
                source.resolve("Main.java").toString(), source.resolve("HiddenBean.java").toString(),
                source.resolve("PublicRecord.java").toString()));
        // No classpath and no explicit root for Peano: service binding must resolve it.
        assertEquals(0, run(javaBin.resolve("java").toString(), "--module-path",
                String.join(File.pathSeparator, api.toString(), spi.toString(), core.toString(), classes.toString()),
                "--module", "peano.bootstrap/io.vidocq.jakartaee.peano.bootstrap.Main"));
        assertTrue(Files.readString(temporary.resolve("process.log")).contains("PEANO_MODULE_OK"));
    }

    @Test
    void applicationEntryOverloadsBehaveAsWithBeanELResolverInAllowMode() throws Exception {
        Path api = Path.of(ExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path core = Path.of(PeanoExpressionFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path spi = Path.of(AccessorProvider.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path source = temporary.resolve("entry-source");
        copyResource("/entry-overload/module-info.java", source.resolve("module-info.java"));
        copyResource("/entry-overload/Main.java", source.resolve("Main.java"));
        Path classes = temporary.resolve("entry-classes");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin");
        assertEquals(0, run(javaBin.resolve("javac").toString(), "--module-path", api.toString(),
                "-d", classes.toString(), source.resolve("module-info.java").toString(),
                source.resolve("Main.java").toString()));
        assertEquals(0, run(javaBin.resolve("java").toString(), "--module-path",
                String.join(File.pathSeparator, api.toString(), spi.toString(), core.toString(), classes.toString()),
                "--module", "peano.entryoverload/io.vidocq.jakartaee.peano.entryoverload.Main"));
        assertTrue(Files.readString(temporary.resolve("process.log")).contains("PEANO_ENTRY_OVERLOAD_OK"));
    }

    private void copyResource(String resource, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (var input = getClass().getResourceAsStream(resource)) {
            if (input == null) throw new IOException("Missing resource " + resource);
            Files.copy(input, target);
        }
    }

    private int run(String... command) throws Exception {
        Path output = temporary.resolve("process.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(output.toFile()).start();
        if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly().waitFor();
            fail("Module bootstrap process still running after " + TIMEOUT_MINUTES + " min"
                    + System.lineSeparator() + Files.readString(output));
        }
        assertEquals(0, process.exitValue(), () -> {
            try {
                return Files.readString(output);
            } catch (IOException error) {
                return error.toString();
            }
        });
        return process.exitValue();
    }
}

