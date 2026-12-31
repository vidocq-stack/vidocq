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
package io.vidocq.jakartaee.cassini.cdi.vauban;

import io.vidocq.jakartaee.cassini.cdi.CassiniScopeExtension;
import io.vidocq.jakartaee.cassini.cdi.CdiBeanProvider;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A resource or a provider whose bean has only qualifiers other than {@code @Default} is served as the bean it is,
 * by both providers: a lookup by class asks for {@code @Default} and found none, so Cassini built the class with its
 * no-arg constructor, without injection, {@code @PostConstruct} nor the instance of its scope (CASSINI-064).
 */
class QualifiedBeanTest {

    /** A qualifier other than {@code @Default}. */
    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Tagged {
    }

    @Dependent
    public static class Answer {
        int value() {
            return 42;
        }
    }

    /** Its bean has {@code @Tagged} and {@code @Any}, no {@code @Default}. */
    @Path("/tagged")
    @Dependent
    @Tagged
    public static class TaggedResource {
        static final AtomicInteger DESTROYED = new AtomicInteger();

        @Inject
        Answer answer;

        boolean postConstructed;

        @PostConstruct
        void created() {
            postConstructed = true;
        }

        @PreDestroy
        void destroyed() {
            DESTROYED.incrementAndGet();
        }

        @GET
        public String get() {
            return String.valueOf(answer.value());
        }
    }

    /** Normal-scoped: served through its client proxy. */
    @Path("/tagged-request")
    @RequestScoped
    @Tagged
    public static class TaggedRequestResource {
        @Inject
        Answer answer;

        @GET
        public String get() {
            return String.valueOf(answer.value());
        }
    }

    /** A pseudo-scope other than {@code @Dependent}: one instance, which no request ends. */
    @Path("/tagged-singleton")
    @Singleton
    @Tagged
    public static class TaggedSingletonResource {
        static final AtomicInteger DESTROYED = new AtomicInteger();

        @PreDestroy
        void destroyed() {
            DESTROYED.incrementAndGet();
        }

        @GET
        public String get() {
            return "singleton";
        }
    }

    /** Declares no scope: {@code CassiniScopeExtension} makes a provider {@code @Dependent}. */
    @Provider
    @Tagged
    public static class TaggedResolver implements ContextResolver<String> {
        @Inject
        Answer answer;

        @Override
        public String getContext(Class<?> type) {
            return String.valueOf(answer.value());
        }
    }

    private VaubanContainer container;
    private List<BeanProvider> providers;

    @BeforeEach
    void start() {
        container = VaubanContainer.builder()
                .addBeanClass(CassiniScopeExtension.class)
                .addBeanClass(Answer.class)
                .addBeanClass(TaggedResource.class)
                .addBeanClass(TaggedRequestResource.class)
                .addBeanClass(TaggedSingletonResource.class)
                .addBeanClass(TaggedResolver.class)
                .build();
        providers = List.of(new VaubanBeanProvider(container), new CdiBeanProvider(CDI.current()));
    }

    @AfterEach
    void stop() {
        container.close();
    }

    @Test
    void theyAreResourceClasses() {
        for (BeanProvider provider : providers) {
            var classes = provider.getResourceClasses();
            assertTrue(classes.containsAll(List.of(TaggedResource.class, TaggedRequestResource.class,
                    TaggedSingletonResource.class, TaggedResolver.class)), classes::toString);
        }
    }

    @Test
    void aDependentResourceIsTheBeanTheContainerBuilds() {
        for (BeanProvider provider : providers) {
            String by = provider.getClass().getSimpleName();
            TaggedResource first = provider.getBean(TaggedResource.class);
            assertEquals("42", first.get(), by + ": the container injected it");
            assertTrue(first.postConstructed, by + ": @PostConstruct ran");
            assertNotSame(first, provider.getBean(TaggedResource.class), by + ": a new instance on each lookup");
            assertSame(first, provider.contextualInstance(TaggedResource.class, first), by + ": no client proxy");
        }
    }

    @Test
    void aProviderIsTheBeanTheContainerBuilds() {
        for (BeanProvider provider : providers) {
            assertEquals("42", provider.getBean(TaggedResolver.class).getContext(String.class),
                    provider.getClass().getSimpleName());
        }
    }

    @Test
    void aDependentResourceForARequestIsDestroyedByItsRelease() {
        for (BeanProvider provider : providers) {
            String by = provider.getClass().getSimpleName();
            TaggedResource.DESTROYED.set(0);
            var forRequest = provider.getRequestBean(TaggedResource.class);
            assertEquals("42", forRequest.instance().get(), by);
            assertNotNull(forRequest.release(), by + ": a @Dependent resource is released");
            forRequest.release().run();
            assertEquals(1, TaggedResource.DESTROYED.get(), by + ": destroyed by its release");
        }
    }

    @Test
    void aNormalScopedResourceIsServedThroughItsClientProxy() {
        container.requestContext().activate();
        try {
            for (BeanProvider provider : providers) {
                String by = provider.getClass().getSimpleName();
                TaggedRequestResource proxy = provider.getBean(TaggedRequestResource.class);
                assertEquals("42", proxy.get(), by + ": the container injected the instance behind it");
                Object instance = provider.contextualInstance(TaggedRequestResource.class, proxy);
                assertNotSame(proxy, instance, by + ": the instance behind the client proxy");
                assertSame(instance, provider.contextualInstance(TaggedRequestResource.class, proxy), by);
                var forRequest = provider.getRequestBean(TaggedRequestResource.class);
                assertEquals("42", forRequest.instance().get(), by);
                assertNull(forRequest.release(), by + ": a @RequestScoped resource is left to its scope");
            }
        } finally {
            container.requestContext().deactivate();
        }
    }

    @Test
    void aSingletonResourceIsOneInstanceNoRequestEnds() {
        for (BeanProvider provider : providers) {
            String by = provider.getClass().getSimpleName();
            TaggedSingletonResource.DESTROYED.set(0);
            var first = provider.getRequestBean(TaggedSingletonResource.class);
            var second = provider.getRequestBean(TaggedSingletonResource.class);
            assertSame(first.instance(), second.instance(), by + ": one instance");
            assertSame(first.instance(), provider.getBean(TaggedSingletonResource.class), by);
            assertNull(first.release(), by + ": a @Singleton resource is not released");
            assertEquals(0, TaggedSingletonResource.DESTROYED.get(), by);
        }
    }
}
