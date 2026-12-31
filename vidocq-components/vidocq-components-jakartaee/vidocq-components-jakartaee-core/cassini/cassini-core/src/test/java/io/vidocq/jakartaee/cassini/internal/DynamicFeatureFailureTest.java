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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A dynamic feature that fails leaves no resource method open: at startup the stack refuses to build, and for a
 * method first met at run time, through a sub-resource locator, the request is refused and the next one runs the
 * features again. A failing feature registers nothing, not even what the features before it registered, and a
 * component it registers that cannot be made is a failure too. {@code FilterRegistry.configure} swallowed the failure
 * and marked the method configured, so a method whose security feature threw ({@code @RolesAllowed}, say) was served
 * with no check for the life of the application (vidocq-security-scans#106, #172).
 */
class DynamicFeatureFailureTest {

    /** The runs of {@link FailsOnce} so far: it throws on the first. */
    static final AtomicInteger RUNS = new AtomicInteger();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void reset() {
        RUNS.set(0);
    }

    /** Refuses every request: stands for a security check, such as the {@code @RolesAllowed} filter. */
    public static final class Deny implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    /** No constructor without arguments: a feature that registers its class cannot make it. */
    public static final class Unmakeable implements ContainerRequestFilter {
        public Unmakeable(String reason) {
            if (reason == null) throw new IllegalArgumentException();
        }

        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    @Path("/guarded")
    public static class Guarded {
        @GET public String get() { return "guarded"; }
    }

    /** Leads, through a locator returning {@code Object}, to a class no route names at startup. */
    @Path("/located")
    public static class Locating {
        @Path("item")
        public Object item() { return new Item(); }
    }

    public static class Item {
        @GET public String get() { return "item"; }
    }

    /** Registers the deny filter, then fails: what it registered must not stay. */
    @Provider
    public static class RegistersThenThrows implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            context.register(new Deny());
            throw new IllegalStateException("cannot read the roles");
        }
    }

    /** Registers the deny filter on {@link Item} once its first run threw. */
    @Provider
    public static class FailsOnce implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            if (info.getResourceClass() != Item.class) return;
            if (RUNS.incrementAndGet() == 1) throw new IllegalStateException("not ready yet");
            context.register(new Deny());
        }
    }

    /** Registers a filter class that cannot be made. */
    @Provider
    public static class RegistersUnmakeable implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            context.register(Unmakeable.class);
        }
    }

    @Test
    void aFeatureThatFailsAtStartupStopsTheStack() {
        var builder = builder(Guarded.class, RegistersThenThrows.class);

        IllegalStateException failure = assertThrows(IllegalStateException.class, builder::build);

        assertTrue(failure.getMessage().contains(RegistersThenThrows.class.getName()), failure.getMessage());
        assertTrue(failure.getMessage().contains("get"), failure.getMessage());
    }

    @Test
    void aFeatureThatFailsForAMethodMetAtRunTimeRefusesTheRequestThenRunsAgain() {
        var stack = builder(Locating.class, FailsOnce.class).build();

        InMemoryExchange first = InMemoryExchange.get("/located/item");
        stack.adapter().dispatch(first).toCompletableFuture().join();
        InMemoryExchange second = InMemoryExchange.get("/located/item");
        stack.adapter().dispatch(second).toCompletableFuture().join();

        assertEquals(500, first.status(), "the method is not served without its features");
        assertEquals(403, second.status(), "the features ran again, and bound their filter");
        assertEquals(2, RUNS.get());
    }

    @Test
    void aComponentAFeatureCannotMakeIsAFailure() {
        var builder = builder(Guarded.class, RegistersUnmakeable.class);

        IllegalStateException failure = assertThrows(IllegalStateException.class, builder::build);

        assertTrue(failure.getMessage().contains(RegistersUnmakeable.class.getName()), failure.getMessage());
    }

    private static io.vidocq.jakartaee.cassini.spi.http.CassiniStack.Builder builder(Class<?>... classes) {
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(classes);
            }
        });
    }
}
