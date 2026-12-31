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

import static io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.BINDINGS;
import static io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.INTERCEPTED;
import static io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.levels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.Extensions;
import io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.Level;
import io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.LevelLiteral;
import io.vidocq.jakartaee.vauban.core.container.EnhancedMethodBindingTest.Traced;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilder;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.interceptor.AroundConstruct;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An interceptor binding an {@code @Enhancement} adds to a class binds what the same annotation on the class binds in
 * the source. Every case runs twice, as in {@link EnhancedMethodBindingTest}: the extension runs at start, then the
 * build freezes it and the start loads the record.
 */
class EnhancedClassBindingTest {

    private static final String HIGH = "high";
    private static final String LOW = "low";
    private static final String BUILT = "built";

    @TempDir
    Path output;

    // ---- an @Inherited binding with a member, whose interceptors see the construction and the callbacks too ----

    @InterceptorBinding
    @Inherited
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR})
    public @interface Zone {
        String value();
    }

    /** What both {@code @Zone} interceptors do. */
    public abstract static class ZoneInterceptor {
        private final String name;

        ZoneInterceptor(String name) {
            this.name = name;
        }

        @AroundConstruct
        public Object construct(InvocationContext context) throws Exception {
            return seen("constructor", context);
        }

        @PostConstruct
        public void created(InvocationContext context) throws Exception {
            seen("created", context);
        }

        @PreDestroy
        public void destroyed(InvocationContext context) throws Exception {
            seen("destroyed", context);
        }

        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            return seen(context.getMethod().getName(), context);
        }

        private Object seen(String what, InvocationContext context) throws Exception {
            INTERCEPTED.add(name + ":" + what + zones(context));
            return context.proceed();
        }
    }

    /** The {@code @Zone} bindings the invocation context gives. */
    private static List<String> zones(InvocationContext context) {
        return context.getInterceptorBindings().stream().filter(Zone.class::isInstance).map(Zone.class::cast)
                .map(Zone::value).toList();
    }

    @Interceptor
    @Priority(2000)
    @Zone(LOW)
    public static class LowZone extends ZoneInterceptor {
        public LowZone() {
            super(LOW);
        }
    }

    @Interceptor
    @Priority(2001)
    @Zone(HIGH)
    public static class HighZone extends ZoneInterceptor {
        public HighZone() {
            super(HIGH);
        }
    }

    // ---- the beans ----

    @Dependent
    public static class Plain {
        public void call() {
            // bound through its class
        }

        @Level(LOW)
        public void own() {
            // its binding replaces the class's
        }
    }

    @Dependent
    @Level(LOW)
    public static class LowClass {
        public void call() {
            // bound through its class
        }
    }

    @Dependent
    public static class Parent {
        public void call() {
            // bound through the class
        }
    }

    @ApplicationScoped
    public static class Child extends Parent {
    }

    /** Carries {@link Traced}. */
    @Traced
    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface Audited {
    }

    @Dependent
    @Audited
    @Level(HIGH)
    public static class Declared {
        public void call() {
            // bound through its class, until an extension removes the bindings
        }

        @Level(LOW)
        public void own() {
            // keeps the binding of the method
        }
    }

    @Dependent
    @Zone(LOW)
    public static class Zoned {
        public void call() {
            // bound through its class, as its subclasses
        }
    }

    @Dependent
    public static class ZonedChild extends Zoned {
    }

    @Dependent
    public static class ZonedSibling extends Zoned {
    }

    @Dependent
    @Traced
    public static final class FinalBean {
        public String call() {
            return "called";
        }
    }

    // ---- the extensions ----

    public static class BindLiteral implements BuildCompatibleExtension {
        @Enhancement(types = {Plain.class, LowClass.class})
        public void bind(ClassConfig config) {
            config.addAnnotation(new LevelLiteral(HIGH, "a literal"));
        }
    }

    public static class BindBuilt implements BuildCompatibleExtension {
        @Enhancement(types = {Plain.class, LowClass.class})
        public void bind(ClassConfig config) {
            config.addAnnotation(AnnotationBuilder.of(Level.class).value(HIGH).member("note", BUILT).build());
        }
    }

    public static class BindParent implements BuildCompatibleExtension {
        @Enhancement(types = Parent.class)
        public void bind(ClassConfig config) {
            config.addAnnotation(AnnotationBuilder.of(Zone.class).value(HIGH).build());
        }
    }

    private static boolean isOf(AnnotationInfo annotation, Class<?> type) {
        return annotation.name().equals(type.getName());
    }

    public static class UnbindAudited implements BuildCompatibleExtension {
        @Enhancement(types = Declared.class)
        public void unbind(ClassConfig config) {
            config.removeAnnotation(annotation -> isOf(annotation, Audited.class));
        }
    }

    public static class UnbindLevel implements BuildCompatibleExtension {
        @Enhancement(types = Declared.class)
        public void unbind(ClassConfig config) {
            config.removeAnnotation(annotation -> isOf(annotation, Level.class));
        }
    }

    public static class UnbindAll implements BuildCompatibleExtension {
        @Enhancement(types = {Declared.class, FinalBean.class})
        public void unbind(ClassConfig config) {
            config.removeAllAnnotations().addAnnotation(Dependent.class);
        }
    }

    /** Removes the binding of the class, and adds another value of it. */
    public static class ReplaceLevel implements BuildCompatibleExtension {
        @Enhancement(types = Declared.class)
        public void replace(ClassConfig config) {
            config.removeAllAnnotations().addAnnotation(Dependent.class).addAnnotation(new LevelLiteral(LOW, "new"));
        }
    }

    /** Runs before {@link UnbindAll}, on the same class. */
    public static class BindDeclared implements BuildCompatibleExtension {
        @Priority(100)
        @Enhancement(types = Declared.class)
        public void bind(ClassConfig config) {
            config.addAnnotation(new LevelLiteral(LOW, "kept"));
        }
    }

    public static class UnbindChild implements BuildCompatibleExtension {
        @Enhancement(types = ZonedChild.class)
        public void unbind(ClassConfig config) {
            config.removeAnnotation(annotation -> isOf(annotation, Zone.class));
        }
    }

    // ---- the cases ----

    @BeforeEach
    void reset() {
        INTERCEPTED.clear();
        BINDINGS.clear();
    }

    private <T> List<String> intercepted(Extensions extensions, Class<T> type, Consumer<T> calls, Class<?>... classes) {
        return EnhancedMethodBindingTest.intercepted(output, extensions, type, calls, classes);
    }

    private static void callBoth(Plain bean) {
        bean.call();
        bean.own();
    }

    /** {@code names} without the bindings the invocation context gave. */
    private static List<String> callbacks(List<String> names) {
        return names.stream().map(name -> name.replaceFirst("\\[.*", "")).toList();
    }

    /** BUG-20261205-74: the interceptors of the other values of the binding ran too. */
    @ParameterizedTest
    @EnumSource
    void theMembersOfALiteralAddedToAClassSelectTheInterceptor(Extensions extensions) {
        assertEquals(List.of("high:call", "low:own"), intercepted(extensions, Plain.class,
                EnhancedClassBindingTest::callBoth, BindLiteral.class));
    }

    @ParameterizedTest
    @EnumSource
    void theMembersOfABuiltAnnotationAddedToAClassSelectTheInterceptor(Extensions extensions) {
        assertEquals(List.of("high:call", "low:own"), intercepted(extensions, Plain.class,
                EnhancedClassBindingTest::callBoth, BindBuilt.class));
    }

    @ParameterizedTest
    @EnumSource
    void anAddedBindingReplacesTheOneOfItsTypeTheClassDeclares(Extensions extensions) {
        assertEquals(List.of("high:call"), intercepted(extensions, LowClass.class, LowClass::call, BindLiteral.class));
    }

    /** The construction and the lifecycle callbacks, on a class that inherits the binding added to its superclass. */
    @ParameterizedTest
    @EnumSource
    void aSubclassInheritsTheMembersOfAnInheritedBinding(Extensions extensions) {
        assertEquals(List.of("high:constructor", "high:created", "high:call"), callbacks(intercepted(extensions,
                Parent.class, Parent::call, LowZone.class, HighZone.class, BindParent.class)));
        assertEquals(List.of("high:constructor", "high:created", "high:call", "high:destroyed"),
                callbacks(intercepted(extensions, Child.class, Child::call,
                        Parent.class, LowZone.class, HighZone.class, BindParent.class)));
    }

    /** BUG-20261205-75: missing for a literal, and for a built annotation once frozen. */
    @ParameterizedTest
    @EnumSource
    void theInvocationContextGivesTheBindingAddedToTheClass(Extensions extensions) {
        intercepted(extensions, Plain.class, EnhancedClassBindingTest::callBoth, BindLiteral.class);
        assertTrue(levels().contains("high/a literal"), levels().toString());
        assertEquals("low/", levels().getLast(), "the binding of the method, in place of the class's");
        BINDINGS.clear();
        intercepted(extensions, Plain.class, Plain::call, BindBuilt.class);
        assertTrue(levels().contains("high/built"), levels().toString());
    }

    @ParameterizedTest
    @EnumSource
    void theContextsOfTheConstructionAndOfTheCallbacksGiveTheBindingAddedToTheClass(Extensions extensions) {
        var seen = intercepted(extensions, Child.class, Child::call,
                Parent.class, LowZone.class, HighZone.class, BindParent.class);
        for (String call : List.of("constructor", "created", "call", "destroyed")) {
            assertTrue(seen.contains("high:" + call + "[high]"), seen.toString());
        }
    }

    private static void callBoth(Declared bean) {
        bean.call();
        bean.own();
    }

    /** What was intercepted but the construction and the callbacks. */
    private static List<String> calls(List<String> names) {
        return names.stream().filter(name -> name.contains(":")).toList();
    }

    /** BUG-20261205-76. A build freezes no removal: the extension runs again at each start, alone. */
    @ParameterizedTest
    @EnumSource
    void aBindingRemovedFromAClassTakesTheOnesItCarries(Extensions extensions) {
        assertEquals(List.of("traced:call", "high:call", "traced:own", "low:own"), calls(intercepted(extensions,
                Declared.class, EnhancedClassBindingTest::callBoth, BindLiteral.class)), "nothing removed");
        assertEquals(List.of("high:call", "low:own"), intercepted(extensions, Declared.class,
                EnhancedClassBindingTest::callBoth, UnbindAudited.class));
        assertEquals(List.of("traced:call", "traced:own", "low:own"), calls(intercepted(extensions, Declared.class,
                EnhancedClassBindingTest::callBoth, UnbindLevel.class)));
    }

    @ParameterizedTest
    @EnumSource
    void removingAllAnnotationsLeavesTheBindingsOfTheMethods(Extensions extensions) {
        assertEquals(List.of("low:own"), intercepted(extensions, Declared.class, EnhancedClassBindingTest::callBoth,
                UnbindAll.class));
        BINDINGS.clear();
        assertEquals(List.of("low:call", "low:own"), intercepted(extensions, Declared.class,
                EnhancedClassBindingTest::callBoth, ReplaceLevel.class));
        assertEquals(List.of("low/new", "low/"), levels());
    }

    /** As for a method: a removal takes away what the source declares, whichever extension runs first. */
    @ParameterizedTest
    @EnumSource
    void aRemovalLeavesTheBindingAnotherExtensionAddedToTheClass(Extensions extensions) {
        assertEquals(List.of("low:call", "low:own"), intercepted(extensions, Declared.class,
                EnhancedClassBindingTest::callBoth, BindDeclared.class, UnbindAll.class));
    }

    /** {@code ClassInfo.annotations()} gives the inherited ones: a removal takes them away, on that class alone. */
    @ParameterizedTest
    @EnumSource
    void anInheritedBindingIsRemovedOnTheConfiguredClassAlone(Extensions extensions) {
        assertEquals(List.of(), intercepted(extensions, ZonedChild.class, ZonedChild::call,
                Zoned.class, LowZone.class, HighZone.class, UnbindChild.class));
        assertEquals(List.of("low:constructor", "low:created", "low:call"), callbacks(intercepted(extensions,
                ZonedSibling.class, ZonedSibling::call, Zoned.class, ZonedChild.class, LowZone.class,
                HighZone.class, UnbindChild.class)));
    }

    /** A bean nothing intercepts any more may be final. */
    @ParameterizedTest
    @EnumSource
    void aFinalClassWithoutItsBindingStarts(Extensions extensions) {
        assertEquals(List.of(), intercepted(extensions, FinalBean.class, FinalBean::call, UnbindAll.class));
    }
}
