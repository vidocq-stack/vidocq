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
package io.vidocq.jakartaee.cassini.internal.runtime;

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A delegate without a server of its own, {@code cassini-client}'s or {@code cassini-servlet}'s, hands the SE bootstrap
 * over to the transport it finds: which delegate comes first must not decide whether the application starts
 * (BUG-20261204-41).
 */
class TransportLookupTest {

    private static final String SERVICES = "META-INF/services/" + RuntimeDelegate.class.getName();

    /** The transport of the class path of {@link OneTransportClassPath}. */
    public static final class FoundTransport extends TransportRuntimeDelegate {
        @Override protected StartedServer start(CassiniHttpAdapter engine, BootstrapSettings settings) {
            return new StartedServer("found by its services file", 4321, () -> { });
        }
    }

    /** A class path with one transport: its class, outside of any named module, and its services file. */
    private static final class OneTransportClassPath extends ClassLoader {
        private final URL services;

        OneTransportClassPath(Path services) throws IOException {
            super(TransportLookupTest.class.getClassLoader());
            this.services = services.toUri().toURL();
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(FoundTransport.class.getName())) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : define(name);
            }
        }

        private Class<?> define(String name) throws ClassNotFoundException {
            try (InputStream in = FoundTransport.class.getResourceAsStream("TransportLookupTest$FoundTransport.class")) {
                byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override protected Enumeration<URL> findResources(String name) {
            return name.equals(SERVICES)
                    ? Collections.enumeration(Collections.singleton(services)) : Collections.emptyEnumeration();
        }
    }

    @Test
    void the_transport_of_the_class_path_starts_the_application(@TempDir Path dir) throws Exception {
        Path services = Files.writeString(dir.resolve("services"), FoundTransport.class.getName());
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(new OneTransportClassPath(services));
        try {
            CassiniRuntimeDelegate withoutServer = new CassiniRuntimeDelegate();
            SeBootstrap.Instance instance = withoutServer
                    .bootstrap(new Application(), withoutServer.createConfigurationBuilder().build())
                    .toCompletableFuture().get(30, TimeUnit.SECONDS);
            assertEquals("found by its services file", instance.unwrap(String.class));
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}
