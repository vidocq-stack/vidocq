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
package io.vidocq.microprofile.cyrano.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.AnnotationValue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generated client lists its interface in Vauban's {@code @ClientProxies}, so that Vauban's processor writes the
 * client proxy of the interface at build. A client becomes {@code @ApplicationScoped} through its
 * {@code <interface>/mp-rest/scope} key, which the start reads: without a proxy written at build, the container
 * built a {@code java.lang.reflect.Proxy} at each start (BUG-20261220-03).
 */
class ClientProxiesListingTest {

    private static final String CLIENT_PROXIES = "Lio/vidocq/jakartaee/vauban/api/ClientProxies;";

    @TempDir
    Path tempDir;

    private File client(String visibility) throws Exception {
        return ProcessorTestHarness.writeSource(tempDir, "t/Api.java", """
                package t;

                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

                @RegisterRestClient
                @Path("/api")
                %sinterface Api {

                    @GET
                    String get();
                }
                """.formatted(visibility));
    }

    /** The types the {@code @ClientProxies} of the generated client lists, by descriptor; empty without one. */
    private static List<String> listed(ProcessorTestHarness.Compilation compilation) throws Exception {
        var bytes = Files.readAllBytes(compilation.outputDir().toPath().resolve("t/Api$$CyranoClient.class"));
        return ClassFile.of().parse(bytes).findAttribute(Attributes.runtimeInvisibleAnnotations()).stream()
                .flatMap(attribute -> attribute.annotations().stream())
                .filter(annotation -> annotation.className().stringValue().equals(CLIENT_PROXIES))
                .flatMap(annotation -> annotation.elements().stream())
                .flatMap(element -> ((AnnotationValue.OfArray) element.value()).values().stream())
                .map(value -> ((AnnotationValue.OfClass) value).className().stringValue())
                .toList();
    }

    @Test
    void aPublicClientInterfaceIsListedWhenVaubanApiIsInSight() throws Exception {
        var compilation = ProcessorTestHarness.compileWithProcessor(tempDir, client("public "));
        assertEquals(List.of("Lt/Api;"), listed(compilation));
    }

    @Test
    void nothingIsListedWithoutVaubanApi() throws Exception {
        var compilation = ProcessorTestHarness.compileWithProcessorWithout(tempDir, "vauban-api", client("public "));
        assertTrue(listed(compilation).isEmpty());
    }

    private File moduleInfo(String requires) throws Exception {
        return ProcessorTestHarness.writeSource(tempDir, "module-info.java", """
                module app {
                    requires io.vidocq.microprofile.cyrano.api;
                    %s
                    exports t;
                }
                """.formatted(requires));
    }

    @Test
    void aNamedModuleThatRequiresVaubanApiListsItsClient() throws Exception {
        var compilation = ProcessorTestHarness.compileModuleWithProcessor(tempDir,
                moduleInfo("requires static io.vidocq.jakartaee.vauban.api;"), client("public "));
        assertEquals(List.of("Lt/Api;"), listed(compilation));
    }

    @Test
    void aNamedModuleThatDoesNotReadVaubanApiListsNothing() throws Exception {
        // vauban-api is on the module path, but the module does not read it: the annotation would not compile.
        var compilation = ProcessorTestHarness.compileModuleWithProcessor(tempDir, moduleInfo(""), client("public "));
        assertTrue(listed(compilation).isEmpty());
    }

    @Test
    void aPackagePrivateClientInterfaceIsNotListed() throws Exception {
        // Vauban's processor refuses it: the proxy implements the interface from another package.
        var compilation = ProcessorTestHarness.compileWithProcessor(tempDir, client(""));
        assertTrue(listed(compilation).isEmpty());
    }
}
