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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.gen.AdapterRegistry;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;

import java.util.Set;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An adapter class that fails verification is a {@link LinkageError}, not an {@code Exception}: the registry must
 * answer the reflective fallback, with a warning naming the resource, like it does for any other adapter that
 * cannot be used.
 */
class BrokenAdapterFallbackTest {

    @Path("/broken")
    public static class Broken {
        @QueryParam("q") String q;

        @GET
        public String get() {
            return "q=" + q;
        }
    }

    /**
     * Loads its own copy of {@link Broken}, and next to it the class the annotation processor would have written for
     * it, with a constructor that does not verify.
     */
    private static final class BrokenLoader extends ClassLoader {
        private final String resourceName = Broken.class.getName();
        private final String adapterName = resourceName + "$$CassiniAdapter";

        BrokenLoader() {
            super(BrokenAdapterFallbackTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(resourceName)) {
                try (var in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
            if (name.equals(adapterName)) {
                byte[] bytes = brokenAdapter(ClassDesc.of(adapterName));
                return defineClass(name, bytes, 0, bytes.length);
            }
            return super.loadClass(name, resolve);
        }
    }

    private static byte[] brokenAdapter(ClassDesc adapter) {
        return ClassFile.of().build(adapter, builder -> builder
                .withFlags(ClassFile.ACC_PUBLIC)
                .withInterfaceSymbols(ResourceAdapter.class.describeConstable().orElseThrow())
                .withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void),
                        ClassFile.ACC_PUBLIC, code -> code
                                .aload(0)
                                .invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                                        MethodTypeDesc.of(ConstantDescs.CD_void))
                                .iconst_0()
                                .areturn()));
    }

    private static Class<?> brokenResource() throws ClassNotFoundException {
        return new BrokenLoader().loadClass(Broken.class.getName());
    }

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Test
    void anAdapterThatFailsVerificationFallsBackToReflectionWithAWarning() throws ClassNotFoundException {
        Class<?> resource = brokenResource();
        try (LogCapture logs = LogCapture.of(AdapterRegistry.class.getName())) {
            assertFalse(AdapterRegistry.lookup(resource).isPresent());
            assertFalse(AdapterRegistry.lookup(resource).isPresent(), "the miss is cached");
            var warnings = logs.atOrAbove(Level.WARNING);
            assertFalse(warnings.isEmpty());
            assertTrue(warnings.stream().anyMatch(r -> r.getMessage().contains(resource.getName())), warnings.toString());
        }
    }

    @Test
    void theRequestsOfAResourceWhoseAdapterFailsVerificationAreServedByReflection() throws ClassNotFoundException {
        Class<?> resource = brokenResource();
        CassiniStack stack = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(resource);
            }
        }).build();
        var exchange = InMemoryExchange.request("GET", "/broken?q=v", null, null);
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        assertEquals("q=v", exchange.responseText());
    }
}
