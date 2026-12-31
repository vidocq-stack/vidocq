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
package io.vidocq.jakartaee.cassini.examples.jdkhttp;

import io.vidocq.jakartaee.cassini.examples.jdkhttp.resource.GreetingResource;
import io.vidocq.jakartaee.cassini.examples.jdkhttp.resource.TodoResource;
import io.vidocq.jakartaee.cassini.jdkhttp.JdkHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.core.Application;

import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * Cassini + JDK HttpServer transport (com.sun.net.httpserver) entry point.
 *
 * <p>The application starts its server itself through {@link CassiniStack}, which gives it the JDK
 * {@code HttpServer}:</p>
 *
 * <pre>{@code
 * var stack = CassiniStack.builder().application(app).build();
 * var server = new JdkHttpAdapter(stack.adapter()).serve(8080);
 * }</pre>
 *
 * <p>The standard {@code SeBootstrap.start(app, config)} works with {@code cassini-jdk-http} too, as
 * {@code cassini-examples-chappe} uses it.</p>
 */
public class Main {

    static void main() throws Exception {
        var stack = CassiniStack.builder()
                .application(new ExamplesApp())
                .build();

        var server = new JdkHttpAdapter(stack.adapter()).serve(8080);

        System.out.println("Cassini JDK HttpServer started on port "
                + server.getAddress().getPort());
        System.out.println("  GET  http://localhost:8080/greetings");
        System.out.println("  GET  http://localhost:8080/greetings/{name}");
        System.out.println("  GET  http://localhost:8080/todos");
        System.out.println("  POST http://localhost:8080/todos");
        System.out.println("CTRL-C to stop.");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        new CountDownLatch(1).await();
    }

    /** JAX-RS Application declaring the example resources. */
    public static final class ExamplesApp extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(GreetingResource.class, TodoResource.class);
        }
    }
}
