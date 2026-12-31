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

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.jakartaee.cassini.spi.security.LocatorGuard;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A {@link LocatorGuard} checks each sub-resource locator before it runs: the first, with the root resource class, before
 * the root is even created; each next one with the class of the object the previous one returned (Jakarta REST 4.0
 * §3.4.1, vidocq-security-scans#344, F201). A refusal is the response of the request, through the exception mappers;
 * nothing past the refused locator runs. Only the final resource method was checked, once the locators had run.
 */
class LocatorGuardTest {

    private static final String DENY = "X-Deny";
    private static final AtomicInteger ROOTS = new AtomicInteger();
    private static final AtomicInteger SUBS = new AtomicInteger();
    private static final AtomicInteger DEEPERS = new AtomicInteger();
    private static final List<String> SEEN = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void reset() {
        ROOTS.set(0);
        SUBS.set(0);
        DEEPERS.set(0);
        SEEN.clear();
    }

    @Path("root")
    public static class Root {
        public Root() {
            ROOTS.incrementAndGet();
        }

        @Path("sub")
        public Sub sub() {
            return new Sub();
        }

        @Path("any")
        public Object any() {
            return new Sub();
        }
    }

    public static class Sub {
        public Sub() {
            SUBS.incrementAndGet();
        }

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return "sub";
        }

        @Path("deeper")
        public Deeper deeper() {
            return new Deeper();
        }
    }

    public static class Deeper {
        public Deeper() {
            DEEPERS.incrementAndGet();
        }

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return "deeper";
        }
    }

    /** Records what it is asked about, and refuses the locator the request names in {@value #DENY}. */
    static final class Recorder implements LocatorGuard {
        @Override
        public void beforeLocator(Class<?> resourceClass, Method locator, SecurityContext securityContext) {
            SEEN.add(resourceClass.getSimpleName() + "#" + locator.getName());
            InMemoryExchange request = (InMemoryExchange) Invoker.currentRequest();
            if (locator.getName().equals(request.firstHeader(DENY))) throw new ForbiddenException();
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().locatorGuard(new Recorder())
            .application(new Application() {
                @Override
                public Set<Class<?>> getClasses() {
                    return Set.of(Root.class);
                }
            }).build();

    private static InMemoryExchange get(String path, String deny) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        if (deny != null) exchange.header(DENY, deny);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void everyLocatorOfAChainIsCheckedWithTheClassItRunsOn() {
        InMemoryExchange exchange = get("/root/sub/deeper", null);
        assertEquals(200, exchange.status(), exchange::responseText);
        assertEquals("deeper", exchange.responseText());
        assertEquals(List.of("Root#sub", "Sub#deeper"), List.copyOf(SEEN));
    }

    @Test
    void aRefusedFirstLocatorRunsNothingNotEvenTheRoot() {
        assertEquals(403, get("/root/sub", "sub").status());
        assertEquals(0, ROOTS.get(), "the root resource is not created");
        assertEquals(0, SUBS.get(), "the locator does not run");
    }

    @Test
    void aRefusedNestedLocatorRunsNothingPastIt() {
        assertEquals(403, get("/root/sub/deeper", "deeper").status());
        assertEquals(1, SUBS.get(), "the first locator ran");
        assertEquals(0, DEEPERS.get(), "the refused one did not");
    }

    @Test
    void aLocatorReturningObjectIsCheckedBeforeTheRootIsCreated() {
        assertEquals(200, get("/root/any", null).status());
        assertEquals(List.of("Root#any"), List.copyOf(SEEN));
        SEEN.clear();
        ROOTS.set(0);
        assertEquals(403, get("/root/any", "any").status());
        assertEquals(0, ROOTS.get(), "the root resource is not created");
    }
}
