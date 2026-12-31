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
package io.vidocq.jakartaee.cassini.it.weld;

import io.vidocq.jakartaee.cassini.cdi.CassiniScopeExtension;
import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.transport.chappe.api.Server;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.ws.rs.core.Application;
import java.lang.annotation.Annotation;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code CassiniScopeExtension} gives a class without a scope its default on Weld as on Vauban: its enhancements
 * named {@code Object} without its subtypes, which Weld reads as {@code java.lang.Object} alone, so a scope-less
 * {@code @Path} class stayed {@code @Dependent} (CASSINI-063).
 */
class WeldDefaultScopeTest {

    private WeldContainer container;

    @BeforeEach
    void start() {
        Lifecycles.reset();
        container = new Weld().disableDiscovery()
                .addBeanClasses(Formats.class, ScopelessResource.class, ScopelessNumberResource.class,
                        ScopelessFilter.class)
                .addBuildCompatibleExtensions(CassiniScopeExtension.class)
                .initialize();
    }

    @AfterEach
    void stop() {
        container.close();
    }

    private Class<? extends Annotation> scopeOf(Class<?> beanClass) {
        for (Bean<?> bean : container.getBeanManager().getBeans(Object.class, Any.Literal.INSTANCE)) {
            if (bean.getBeanClass() == beanClass) {
                return bean.getScope();
            }
        }
        throw new AssertionError("no bean of " + beanClass);
    }

    @Test
    void aClassWithoutAScopeGetsTheDefaultOfItsKind() {
        assertAll(
                () -> assertEquals(RequestScoped.class, scopeOf(ScopelessResource.class), "@Path class"),
                () -> assertEquals(Dependent.class, scopeOf(ScopelessNumberResource.class),
                        "generic @Path class (CDI 4.1 §3.1)"),
                () -> assertEquals(Dependent.class, scopeOf(ScopelessFilter.class), "@Provider class"));
    }

    @Test
    void aResourceWithoutAScopeLivesForItsRequest() throws Exception {
        var stack = CassiniStack.builder().application(new Application() {}).build();
        Server server = Server.builder().host("127.0.0.1").port(0)
                .handler(new ChappeHttpAdapter(stack.adapter())).build();
        server.start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int request = 0; request < 2; request++) {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + server.port() + "/scopeless")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                assertEquals("scopeless:42", response.body());
                assertEquals("yes", response.headers().firstValue(ScopelessFilter.HEADER).orElse(null));
            }
        } finally {
            server.stop();
        }
        assertAll(
                () -> assertEquals(2, Lifecycles.createdCount(ScopelessResource.class), "one per request"),
                () -> assertEquals(2, Lifecycles.destroyedCount(ScopelessResource.class),
                        "destroyed with its request context"));
    }
}
