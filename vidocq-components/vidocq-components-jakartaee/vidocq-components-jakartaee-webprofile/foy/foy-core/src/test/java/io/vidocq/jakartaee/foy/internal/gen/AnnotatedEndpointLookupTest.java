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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.internal.boot.ComponentFactory;
import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.WebComponent;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The component factory gives what calls the annotated methods of a WebSocket endpoint. */
class AnnotatedEndpointLookupTest {

    /** A companion as {@code foy-processor} generates it for a {@code @ServerEndpoint} class. */
    abstract static class Companion implements WebComponent, AnnotatedEndpoint {
        @Override
        public EndpointDescriptor endpoint() {
            return new EndpointDescriptor("/" + type().getSimpleName(), List.of(), List.of(), List.of(), null, List.of());
        }

        @Override
        public Object call(int method, Object target, Object[] arguments) {
            throw new IllegalArgumentException("no method " + method);
        }
    }

    public static class Chat {
    }

    /** The companion of {@link Chat}. */
    @SuppressWarnings("java:S101") // the name the container looks for
    public static final class Chat$$FoyComponent extends Companion {
        @Override
        public Class<?> type() {
            return Chat.class;
        }

        @Override
        public WebComponentDescriptor descriptor() {
            return WebComponentDescriptor.plain();
        }

        @Override
        public Object newInstance() {
            return new Chat();
        }
    }

    /** A servlet that is an endpoint too, whose security its companion does not know. */
    @ServletSecurity
    public static class Both extends HttpServlet {
        private static final long serialVersionUID = 1L;
    }

    /** The companion of {@link Both}. */
    @SuppressWarnings("java:S101") // the name the container looks for
    public static final class Both$$FoyComponent extends Companion {
        @Override
        public Class<?> type() {
            return Both.class;
        }

        @Override
        public WebComponentDescriptor descriptor() {
            return WebComponentDescriptor.plain().withKind(WebComponentDescriptor.Kind.SERVLET);
        }

        @Override
        public Object newInstance() {
            return new Both();
        }
    }

    public static class Plain {
    }

    private final RegistryComponentFactory factory =
            RegistryComponentFactory.forClassLoader(getClass().getClassLoader());

    @Test
    void theCompanionOfAnEndpointIsFound() {
        assertEquals("/Chat", factory.annotatedEndpoint(Chat.class).orElseThrow().endpoint().path());
    }

    @Test
    void theInheritedSecurityOfAServletDoesNotHideIt() {
        assertNotNull(factory.descriptor(Both.class).servletSecurity(), "precondition");
        assertEquals("/Both", factory.annotatedEndpoint(Both.class).orElseThrow().endpoint().path());
    }

    @Test
    void anotherClassHasNone() {
        assertTrue(factory.annotatedEndpoint(Plain.class).isEmpty());
        assertTrue(ComponentFactory.reflective(getClass().getClassLoader()).annotatedEndpoint(Chat.class).isEmpty());
    }
}
