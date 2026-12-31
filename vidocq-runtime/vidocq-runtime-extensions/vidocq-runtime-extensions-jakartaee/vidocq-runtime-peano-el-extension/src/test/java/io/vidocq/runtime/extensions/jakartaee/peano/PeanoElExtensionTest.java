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

package io.vidocq.runtime.extensions.jakartaee.peano;

import java.util.*;
import java.nio.file.*;
import java.io.File;
import java.util.concurrent.TimeUnit;
import jakarta.el.*;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.StartupReportSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PeanoElExtensionTest {
    @TempDir Path temporary;

    @Test void namedApplicationDiscoversTheExtensionInBothReflectionModes() throws Exception {
        Path source=temporary.resolve("sources"),classes=temporary.resolve("classes");
        Files.createDirectories(source); Files.createDirectories(classes);
        Files.writeString(source.resolve("module-info.java"),"""
                module peano.runtimeconsumer {
                    requires io.vidocq.runtime.extensions.jakartaee.peano;
                    requires io.vidocq.runtime.spi;
                    uses io.vidocq.runtime.spi.VidocqExtension;
                }
                """);
        Files.writeString(source.resolve("Main.java"),"""
                package consumer;
                import jakarta.el.*;
                import io.vidocq.runtime.spi.VidocqExtension;
                import java.util.ServiceLoader;
                public class Main {
                    public static void main(String[] args) {
                        var extension=ServiceLoader.load(VidocqExtension.class).stream()
                            .map(ServiceLoader.Provider::get).filter(value->value.name().equals("peano-el"))
                            .findFirst().orElseThrow();
                        var factory=ExpressionFactory.newInstance();
                        if (!factory.getClass().getModule().getName().equals("io.vidocq.jakartaee.peano.core")) throw new AssertionError();
                        if (!Long.valueOf(27).equals(new ELProcessor().eval("(7+2)*3"))) throw new AssertionError();
                        if (!Main.class.getModule().isNamed()) throw new AssertionError();
                        extension.onStart(null); extension.onStop();
                        System.out.println("PEANO_RUNTIME_CONSUMER_OK");
                    }
                }
                """);
        String modulePath=ModuleLayer.boot().configuration().modules().stream()
                .map(module->module.reference().location()).flatMap(Optional::stream)
                .filter(uri->uri.getScheme().equals("file")).map(uri->Path.of(uri).toString())
                .collect(java.util.stream.Collectors.joining(File.pathSeparator));
        run(List.of(binary("javac"),"--module-path",modulePath,"-d",classes.toString(),
                source.resolve("module-info.java").toString(),source.resolve("Main.java").toString()));
        for (String mode:List.of("allow","deny")) {
            assertTrue(run(List.of(binary("java"),"-Dpeano.reflection="+mode,"--module-path",
                    modulePath+File.pathSeparator+classes,"--module","peano.runtimeconsumer/consumer.Main"))
                    .contains("PEANO_RUNTIME_CONSUMER_OK"));
        }
    }
    private String binary(String name) { return Path.of(System.getProperty("java.home"),"bin",name).toString(); }
    private String run(List<String> command) throws Exception {
        Path log=temporary.resolve("process.log");
        var process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(60,TimeUnit.SECONDS));
        String output=Files.readString(log); assertEquals(0,process.exitValue(),output); return output;
    }
    @Test void extensionRegistersItsServiceAndActivatesTheStandardProvider() {
        var extension=new PeanoElExtension();
        assertEquals("peano-el",extension.name());
        var registration=extension.getClass().getModule().getDescriptor().provides().stream()
                .filter(service->service.service().equals(VidocqExtension.class.getName())).findFirst().orElseThrow();
        assertEquals(List.of(PeanoElExtension.class.getName()),registration.providers());
        var factory=ExpressionFactory.newInstance();
        assertEquals("io.vidocq.jakartaee.peano.core",factory.getClass().getModule().getName());
        assertEquals((Object)27L,new ELProcessor().eval("(7+2)*3"));
    }
    @Test void startupReportUsesOnlyLifecycleFactsAndClearsOnStop() {
        var extension=new PeanoElExtension();
        extension.onStart(null);
        var section=new Section(); extension.contribute(null,section);
        assertEquals("el",extension.id());
        assertEquals("Expression Language (Peano)",extension.title());
        assertEquals("Jakarta EL 6.0",section.summary);
        assertEquals("io.vidocq.jakartaee.peano.core",section.rows.get("provider module"));
        extension.onStop();
        section=new Section(); extension.contribute(null,section);
        assertEquals("not initialized",section.rows.get("provider module"));
    }
    /** The report shows the bound of peano.maxNumberDigits, and an invalid value stops the start (BUG-20261211-45). */
    @Test void startupReportShowsTheNumberDigitsBoundAndAnInvalidOneStopsTheStart() {
        String previous=System.getProperty(MAX_DIGITS);
        try {
            System.clearProperty(MAX_DIGITS);
            assertEquals("1000",reportedBound());
            System.setProperty(MAX_DIGITS," 5000 ");
            assertEquals("5000",reportedBound());
            for (String invalid:List.of("0","-1","many","")) {
                System.setProperty(MAX_DIGITS,invalid);
                assertEquals("invalid: \""+invalid+"\" (expected a positive integer)",reportedBound());
                var extension=new PeanoElExtension();
                // The service loader wraps it in a ServiceConfigurationError, as an invalid peano.reflection.
                var refused=assertThrows(Throwable.class,()->extension.onStart(null),invalid);
                assertTrue(causes(refused).contains("Invalid peano.maxNumberDigits value"),causes(refused));
            }
        } finally {
            if (previous==null) System.clearProperty(MAX_DIGITS); else System.setProperty(MAX_DIGITS,previous);
        }
    }
    private static final String MAX_DIGITS="peano.maxNumberDigits";
    private static Object reportedBound() {
        var section=new Section(); new PeanoElExtension().contribute(null,section);
        return section.rows.get("max number digits");
    }
    private static String causes(Throwable failure) {
        var messages=new StringBuilder();
        for (Throwable cause=failure;cause!=null;cause=cause.getCause()) messages.append(cause).append('\n');
        return messages.toString();
    }
    private static final class Section implements StartupReportSection {
        String summary;
        final Map<String,Object> rows=new LinkedHashMap<>();
        @Override public StartupReportSection summary(String value) { summary=value; return this; }
        @Override public StartupReportSection row(String key,Object value) { rows.put(key,value); return this; }
        @Override public StartupReportSection list(String key,Collection<String> values) { return this; }
        @Override public StartupReportSection secret(String key,boolean value) { return this; }
        @Override public StartupReportSection listener(String name,String uri) { return this; }
        @Override public StartupReportSection route(String listener,String method,String path,String handler) { return this; }
        @Override public StartupReportSection anomaly(String code,String message,String hint) { throw new AssertionError(message); }
    }
}
