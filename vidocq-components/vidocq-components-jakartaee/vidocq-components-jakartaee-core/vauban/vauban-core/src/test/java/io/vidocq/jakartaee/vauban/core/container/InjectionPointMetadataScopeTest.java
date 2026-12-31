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
package io.vidocq.jakartaee.vauban.core.container;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CDI 4.1, "Injection point metadata": "If a bean that declares any scope other than {@code @Dependent} has an
 * injection point of type {@code InjectionPoint} and qualifier {@code @Default}, the container automatically detects
 * the problem and treats it as a definition error" (CDI TCK {@code NormalScopedBeanWithInjectionPoint}, in the Lite
 * part). Such a bean is shared by the injection points it is injected into, so there is no single one to describe.
 */
@DisplayName("BUG-20261222-60 - only a @Dependent bean may have InjectionPoint injected")
class InjectionPointMetadataScopeTest {

    @RequestScoped
    public static class InField {
        @Inject
        InjectionPoint point;
    }

    @ApplicationScoped
    public static class InConstructor {
        final InjectionPoint point;

        protected InConstructor() {
            this(null);
        }

        @Inject
        public InConstructor(InjectionPoint point) {
            this.point = point;
        }
    }

    @ApplicationScoped
    public static class InInitializer {
        InjectionPoint point;

        @Inject
        void init(InjectionPoint injected) {
            point = injected;
        }
    }

    /** {@code @Singleton} is no normal scope, and is not {@code @Dependent} either. */
    @Singleton
    public static class InSingleton {
        @Inject
        InjectionPoint point;
    }

    @ApplicationScoped
    public static class InObserver {
        String seen;

        void on(@Observes String event, InjectionPoint point) {
            seen = event + point;
        }
    }

    @ApplicationScoped
    public static class InStaticObserver {
        static String seen;

        static void on(@Observes String event, InjectionPoint point) {
            seen = event + point;
        }
    }

    /** No bean-defining annotation: no bean, and its members are its subclasses'. */
    public static class PointHolder {
        @Inject
        InjectionPoint point;
    }

    public static class PointTaker {
        InjectionPoint point;

        @Inject
        void take(InjectionPoint injected) {
            point = injected;
        }
    }

    @ApplicationScoped
    public static class InInheritedField extends PointHolder {
    }

    @ApplicationScoped
    public static class InInheritedInitializer extends PointTaker {
    }

    /** Overrides the initializer with a method that is none: no injection point is left. */
    @ApplicationScoped
    public static class OverridesInitializer extends PointTaker {
        @Override
        void take(InjectionPoint injected) {
            throw new IllegalStateException("not an initializer: " + injected);
        }
    }

    public static class Produced {
        final String member;

        protected Produced() {
            this(null);
        }

        Produced(String member) {
            this.member = member;
        }
    }

    @Dependent
    public static class ScopedProducer {
        @Produces
        @RequestScoped
        Produced produce(InjectionPoint point) {
            return new Produced(point.getMember().getName());
        }
    }

    /** The scope that counts is the producer method's, not its class's. */
    @ApplicationScoped
    public static class DependentProducer {
        @Produces
        Produced produce(InjectionPoint point) {
            return new Produced(point.getMember().getName());
        }
    }

    @Dependent
    public static class DependentPart extends PointHolder {
        final InjectionPoint constructed;
        InjectionPoint initialized;

        @Inject
        public DependentPart(InjectionPoint constructed) {
            this.constructed = constructed;
        }

        @Inject
        void init(InjectionPoint injected) {
            initialized = injected;
        }
    }

    @Dependent
    public static class User {
        @Inject
        DependentPart part;

        @Inject
        Produced produced;
    }

    /** What Cassini's {@code @Path} is to its scope extension: a class that names no scope of its own. */
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Resource {
    }

    @Resource
    public static class ScopedByAnExtension {
        @Inject
        InjectionPoint point;
    }

    public static class RequestScopeExtension implements BuildCompatibleExtension {
        @Enhancement(types = Object.class, withAnnotations = Resource.class)
        public void addScope(ClassConfig clazz) {
            clazz.addAnnotation(RequestScoped.class);
        }
    }

    public static class DependentScopeExtension implements BuildCompatibleExtension {
        @Enhancement(types = Object.class, withAnnotations = Resource.class)
        public void addScope(ClassConfig clazz) {
            clazz.addAnnotation(Dependent.class);
        }
    }

    @ParameterizedTest
    @ValueSource(classes = {InField.class, InConstructor.class, InInitializer.class, InSingleton.class,
            InObserver.class, InStaticObserver.class, ScopedProducer.class})
    @DisplayName("an InjectionPoint injected into a bean of another scope is a definition error")
    void anInjectionPointInABeanOfAnotherScopeIsADefinitionError(Class<?> beanClass) {
        assertRefused(VaubanContainer.builder().addBeanClass(beanClass), beanClass);
    }

    @ParameterizedTest
    @ValueSource(classes = {InInheritedField.class, InInheritedInitializer.class})
    @DisplayName("an InjectionPoint a bean of another scope inherits is a definition error")
    void anInheritedInjectionPointInABeanOfAnotherScopeIsADefinitionError(Class<?> beanClass) {
        assertRefused(VaubanContainer.builder().addBeanClass(beanClass)
                .addBeanClass(beanClass.getSuperclass()), beanClass);
    }

    @ParameterizedTest
    @ValueSource(classes = {InInheritedField.class, InInheritedInitializer.class})
    @DisplayName("nor does it matter that the deployment leaves the superclass out")
    void anInjectionPointInheritedFromOutsideTheDeploymentIsADefinitionError(Class<?> beanClass) {
        assertRefused(VaubanContainer.builder().addBeanClass(beanClass), beanClass);
    }

    @Test
    @DisplayName("an initializer the bean overrides is no injection point")
    void anOverriddenInitializerIsNoInjectionPoint() {
        try (var container = VaubanContainer.builder().addBeanClass(OverridesInitializer.class)
                .addBeanClass(PointTaker.class).build()) {
            assertEquals(1, container.getBeanManager().getBeans(OverridesInitializer.class).size());
        }
    }

    @Test
    @DisplayName("the scope an extension adds counts as a declared one")
    void theScopeAnExtensionAddsCounts() {
        assertRefused(VaubanContainer.builder().addBeanClass(ScopedByAnExtension.class)
                .addBeanClass(RequestScopeExtension.class), ScopedByAnExtension.class);

        try (var container = VaubanContainer.builder().addBeanClass(ScopedByAnExtension.class)
                .addBeanClass(DependentScopeExtension.class).build()) {
            assertEquals(1, container.getBeanManager().getBeans(ScopedByAnExtension.class).size());
        }
    }

    @Test
    @DisplayName("a @Dependent bean and a @Dependent producer of a scoped class get it")
    void aDependentBeanGetsItsInjectionPoint() {
        try (var container = VaubanContainer.builder().addBeanClass(DependentPart.class)
                .addBeanClass(PointHolder.class).addBeanClass(DependentProducer.class)
                .addBeanClass(User.class).build()) {
            var user = container.select(User.class);

            assertEquals("part", user.part.constructed.getMember().getName());
            assertEquals("part", user.part.initialized.getMember().getName());
            assertEquals("part", user.part.point.getMember().getName());
            assertEquals("produced", user.produced.member);
        }
    }

    private static void assertRefused(VaubanContainerBuilder builder, Class<?> beanClass) {
        var refused = assertThrows(DefinitionException.class, builder::build, "the container started");
        assertTrue(refused.getMessage().contains("Illegal injection of InjectionPoint")
                && refused.getMessage().contains(beanClass.getName()), refused::getMessage);
    }
}
