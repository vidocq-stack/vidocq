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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.extensions.FrozenExtensions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilder;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.MetaAnnotations;
import jakarta.enterprise.inject.build.compatible.spi.MethodConfig;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.util.AnnotationLiteral;
import jakarta.enterprise.util.Nonbinding;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundConstruct;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An interceptor binding an {@code @Enhancement} adds to a method, or to a constructor, binds what the same annotation
 * binds in the source: that method or constructor, not its neighbours (BUG-20261205-70). Every case runs twice: the
 * extension runs at start, then the build freezes it and the start loads the record.
 */
class EnhancedMethodBindingTest {

    private static final String TRACED = "traced";
    private static final String PLAIN = "plain";
    private static final String HIGH = "high";
    private static final String LOW = "low";

    /** What the interceptors saw, {@code interceptor:method}. */
    static final List<String> INTERCEPTED = new CopyOnWriteArrayList<>();

    /** The interceptor bindings the invocation context of the last {@link LevelInterceptor} call gave. */
    static final List<Set<Annotation>> BINDINGS = new CopyOnWriteArrayList<>();

    /** How the extensions of a case reach the deployment. */
    enum Extensions { AT_START, FROZEN }

    @TempDir
    Path output;

    // ---- the bindings and their interceptors ----

    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR})
    public @interface Traced {
    }

    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Level {
        String value();

        @Nonbinding String note() default "";
    }

    /** A {@code @Level} an extension adds as an instance. */
    @SuppressWarnings("ClassExplicitlyAnnotation")
    public static final class LevelLiteral extends AnnotationLiteral<Level> implements Level {
        private static final long serialVersionUID = 1L;
        private final String value;
        private final String note;

        LevelLiteral(String value, String note) {
            this.value = value;
            this.note = note;
        }

        @Override
        public String value() {
            return value;
        }

        @Override
        public String note() {
            return note;
        }
    }

    /** An interceptor binding by the extension {@link BindCustom} alone. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Custom {
    }

    @Interceptor
    @Priority(1000)
    @Traced
    public static class TracedInterceptor {
        @PostConstruct
        public void created(InvocationContext context) throws Exception {
            INTERCEPTED.add("created");
            context.proceed();
        }

        @AroundConstruct
        public Object construct(InvocationContext context) throws Exception {
            INTERCEPTED.add("constructor");
            return context.proceed();
        }

        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            INTERCEPTED.add(TRACED + ":" + context.getMethod().getName());
            return context.proceed();
        }
    }

    @Interceptor
    @Priority(1001)
    @Level(LOW)
    public static class LowInterceptor {
        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            INTERCEPTED.add(LOW + ":" + context.getMethod().getName());
            BINDINGS.add(context.getInterceptorBindings());
            return context.proceed();
        }
    }

    @Interceptor
    @Priority(1002)
    @Level(value = HIGH, note = "the interceptor's")
    public static class HighInterceptor {
        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            INTERCEPTED.add(HIGH + ":" + context.getMethod().getName());
            BINDINGS.add(context.getInterceptorBindings());
            return context.proceed();
        }
    }

    @Interceptor
    @Priority(1003)
    @Custom
    public static class CustomInterceptor {
        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            INTERCEPTED.add("custom:" + context.getMethod().getName());
            return context.proceed();
        }
    }

    // ---- the beans ----

    /** The binding in the source: what each enhanced bean is compared with. */
    @Dependent
    public static class Declared {
        @Traced
        public void traced() {
            // intercepted
        }

        public void plain() {
            // not intercepted
        }
    }

    @Dependent
    public static class Enhanced {
        public void traced() {
            // intercepted when an extension binds it
        }

        public void plain() {
            // not intercepted
        }
    }

    @Dependent
    public static class Overloads {
        public void load() {
            // not intercepted
        }

        public void load(String name) {
            // intercepted
        }

        public void load(List<String> names) {
            // not intercepted
        }

        public <T extends Number> void load(T number) {
            // not intercepted
        }
    }

    public static class Parent<T extends Number> {
        public void inherited(T number) {
            // intercepted on the bean whose class the extension configures
        }

        public void other() {
            // not intercepted
        }
    }

    @Dependent
    public static class Child extends Parent<Integer> {
    }

    @Dependent
    public static class Sibling extends Parent<Integer> {
    }

    @Dependent
    public static class SourceAndAdded {
        @Traced
        public void both() {
            // @Traced in the source, @Level added
        }

        @Traced
        public void source() {
            // @Traced only
        }
    }

    @Dependent
    @Level(LOW)
    public static class LowClass {
        public void high() {
            // the extension gives it @Level(HIGH), which replaces the class's
        }

        public void low() {
            // the binding of the class
        }
    }

    @Dependent
    public static class Removed {
        @Traced
        @Level(HIGH)
        public void one() {
            // loses @Traced
        }

        @Traced
        @Level(HIGH)
        public void all() {
            // loses both
        }

        @Traced
        public void replaced() {
            // loses all, gains @Level(HIGH)
        }

        @Traced
        public void kept() {
            // keeps its binding
        }
    }

    /** Nothing can be intercepted on a final class. */
    @Dependent
    public static final class FinalBean {
        public void traced() {
            // an extension binds it
        }
    }

    @Dependent
    public static class DeclaredConstructor {
        @Inject
        @Traced
        public DeclaredConstructor() {
            // @AroundConstruct
        }

        public void plain() {
            // not intercepted
        }
    }

    @Dependent
    public static class EnhancedConstructor {
        @Inject
        public EnhancedConstructor() {
            // @AroundConstruct when an extension binds it
        }

        public void plain() {
            // not intercepted
        }
    }

    // ---- the extensions ----

    private static void on(ClassConfig config, String method, Consumer<MethodConfig> change) {
        config.methods().stream().filter(candidate -> candidate.info().name().equals(method)).forEach(change);
    }

    public static class BindTraced implements BuildCompatibleExtension {
        @Enhancement(types = Enhanced.class)
        public void bind(ClassConfig config) {
            on(config, TRACED, method -> method.addAnnotation(Traced.class));
        }
    }

    /** Binds the other method of {@link Enhanced}. */
    public static class BindPlain implements BuildCompatibleExtension {
        @Enhancement(types = Enhanced.class)
        public void bind(ClassConfig config) {
            on(config, PLAIN, method -> method.addAnnotation(new LevelLiteral(HIGH, "the extension's")));
        }
    }

    /** Each form of {@code addAnnotation} that carries members. */
    public static class BindLevels implements BuildCompatibleExtension {
        @Enhancement(types = Enhanced.class)
        public void bind(ClassConfig config) {
            on(config, TRACED, method -> method.addAnnotation(
                    AnnotationBuilder.of(Level.class).value(HIGH).member("note", "built").build()));
            on(config, PLAIN, method -> method.addAnnotation(new LevelLiteral(LOW, "a literal")));
        }
    }

    public static class BindOverload implements BuildCompatibleExtension {
        @Enhancement(types = Overloads.class)
        public void bind(MethodConfig method) {
            if (method.info().parameters().size() == 1 && method.info().parameters().getFirst().type().isClass()) {
                method.addAnnotation(Traced.class);
            }
        }
    }

    public static class BindInherited implements BuildCompatibleExtension {
        @Enhancement(types = Child.class)
        public void bind(ClassConfig config) {
            on(config, "inherited", method -> method.addAnnotation(Traced.class));
        }
    }

    public static class BindBoth implements BuildCompatibleExtension {
        @Enhancement(types = SourceAndAdded.class)
        public void bind(ClassConfig config) {
            on(config, "both", method -> method.addAnnotation(new LevelLiteral(HIGH, "")));
        }
    }

    public static class BindHigh implements BuildCompatibleExtension {
        @Enhancement(types = LowClass.class)
        public void bind(ClassConfig config) {
            on(config, HIGH, method -> method.addAnnotation(new LevelLiteral(HIGH, "")));
        }
    }

    public static class Unbind implements BuildCompatibleExtension {
        @Enhancement(types = Removed.class)
        public void unbind(ClassConfig config) {
            on(config, "one", method -> method.removeAnnotation(
                    annotation -> annotation.name().equals(Traced.class.getName())));
            on(config, "all", MethodConfig::removeAllAnnotations);
            on(config, "replaced", method -> method.removeAllAnnotations().addAnnotation(new LevelLiteral(HIGH, "")));
        }
    }

    /** Runs after {@link BindBoth}. */
    public static class UnbindSource implements BuildCompatibleExtension {
        @Priority(5000)
        @Enhancement(types = SourceAndAdded.class)
        public void unbind(ClassConfig config) {
            on(config, "both", MethodConfig::removeAllAnnotations);
        }
    }

    public static class BindFinalBean implements BuildCompatibleExtension {
        @Enhancement(types = FinalBean.class)
        public void bind(ClassConfig config) {
            on(config, TRACED, method -> method.addAnnotation(Traced.class));
        }
    }

    public static class BindConstructor implements BuildCompatibleExtension {
        @Enhancement(types = EnhancedConstructor.class)
        public void bind(ClassConfig config) {
            config.constructors().forEach(constructor -> constructor.addAnnotation(Traced.class));
        }
    }

    public static class BindCustom implements BuildCompatibleExtension {
        @Discovery
        public void declare(MetaAnnotations metaAnnotations) {
            metaAnnotations.addInterceptorBinding(Custom.class);
        }

        @Enhancement(types = Enhanced.class)
        public void bind(ClassConfig config) {
            on(config, TRACED, method -> method.addAnnotation(Custom.class));
        }
    }

    // ---- the cases ----

    @BeforeEach
    void reset() {
        INTERCEPTED.clear();
        BINDINGS.clear();
    }

    private <T> List<String> intercepted(Extensions extensions, Class<T> type, Consumer<T> calls, Class<?>... classes) {
        return intercepted(output, extensions, type, calls, classes);
    }

    /** Runs {@code calls} on a bean of {@code type} in a deployment of {@code classes}, and gives what was intercepted. */
    static <T> List<String> intercepted(Path output, Extensions extensions, Class<T> type, Consumer<T> calls,
            Class<?>... classes) {
        if (extensions == Extensions.FROZEN) {
            FrozenExtensions.Outcome outcome = deployment(output, type, classes).freezeExtensions(output);
            assertTrue(outcome.frozen(), outcome.reason());
        }
        INTERCEPTED.clear();
        try (VaubanContainer container = deployment(output, type, classes).build()) {
            assertEquals(extensions == Extensions.FROZEN, container.extensionsAtStart().frozen());
            calls.accept(container.select(type));
        }
        return List.copyOf(INTERCEPTED);
    }

    static VaubanContainerBuilder deployment(Path output, Class<?> type, Class<?>... classes) {
        try {
            VaubanContainerBuilder builder = VaubanContainer.builder().classLoader(
                    new URLClassLoader(new URL[] {output.toUri().toURL()}, EnhancedMethodBindingTest.class.getClassLoader()));
            builder.addBeanClass(type).addBeanClass(TracedInterceptor.class).addBeanClass(LowInterceptor.class)
                    .addBeanClass(HighInterceptor.class);
            for (Class<?> added : classes) {
                builder.addBeanClass(added);
            }
            return builder;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void callBoth(Enhanced bean) {
        bean.traced();
        bean.plain();
    }

    /** The {@code @Level} of each intercepted call, {@code value/note}. */
    static List<String> levels() {
        return BINDINGS.stream().map(bindings -> bindings.stream().filter(Level.class::isInstance)
                .map(Level.class::cast).map(level -> level.value() + "/" + level.note())
                .collect(Collectors.joining(","))).toList();
    }

    @ParameterizedTest
    @EnumSource(value = Extensions.class, names = "AT_START")
    void aBindingTheSourceDeclaresOnAMethodBindsThatMethodOnly(Extensions extensions) {
        assertEquals(List.of("traced:traced"), intercepted(extensions, Declared.class, bean -> {
            bean.traced();
            bean.plain();
        }));
    }

    @ParameterizedTest
    @EnumSource
    void aBindingAnExtensionAddsToAMethodBindsThatMethodOnly(Extensions extensions) {
        assertEquals(List.of("traced:traced"), intercepted(extensions, Enhanced.class,
                EnhancedMethodBindingTest::callBoth, BindTraced.class),
                "neither the other method nor the creation of the bean");
    }

    @ParameterizedTest
    @EnumSource
    void twoExtensionsBindEachTheirMethod(Extensions extensions) {
        assertEquals(List.of("traced:traced", "high:plain"), intercepted(extensions, Enhanced.class,
                EnhancedMethodBindingTest::callBoth, BindTraced.class, BindPlain.class));
    }

    @ParameterizedTest
    @EnumSource
    void theMembersOfAnAddedBindingSelectTheInterceptor(Extensions extensions) {
        assertEquals(List.of("high:traced", "low:plain"), intercepted(extensions, Enhanced.class,
                EnhancedMethodBindingTest::callBoth, BindLevels.class), "the non-binding note takes no part");
        assertEquals(List.of("high/built", "low/a literal"), levels(), "InvocationContext.getInterceptorBindings()");
    }

    @ParameterizedTest
    @EnumSource
    void anOverloadIsBoundAlone(Extensions extensions) {
        var parameters = new CopyOnWriteArrayList<Integer>();
        assertEquals(List.of("traced:load"), intercepted(extensions, Overloads.class, bean -> {
            bean.load();
            bean.load(List.of());
            bean.load(1);
            parameters.add(INTERCEPTED.size());
            bean.load("name");
        }, BindOverload.class));
        assertEquals(List.of(0), parameters, "the other overloads");
    }

    @ParameterizedTest
    @EnumSource
    void anInheritedMethodIsBoundOnTheConfiguredBeanOnly(Extensions extensions) {
        assertEquals(List.of("traced:inherited"), intercepted(extensions, Child.class, bean -> {
            bean.inherited(1);
            bean.other();
        }, Sibling.class, BindInherited.class));
        assertEquals(List.of(), intercepted(extensions, Sibling.class, bean -> bean.inherited(1), Child.class,
                BindInherited.class));
    }

    @ParameterizedTest
    @EnumSource
    void anAddedBindingJoinsTheOneOfTheSource(Extensions extensions) {
        assertEquals(List.of("traced:both", "high:both", "traced:source"), intercepted(extensions,
                SourceAndAdded.class, bean -> {
                    bean.both();
                    bean.source();
                }, BindBoth.class));
    }

    /** Jakarta Interceptors 2.2, 3.3: a binding of a method replaces the one of its type the class has. */
    @ParameterizedTest
    @EnumSource
    void anAddedBindingReplacesTheOneOfItsTypeOnTheClass(Extensions extensions) {
        assertEquals(List.of("high:high", "low:low"), intercepted(extensions, LowClass.class, bean -> {
            bean.high();
            bean.low();
        }, BindHigh.class));
        assertEquals(List.of("high/", "low/"), levels());
    }

    /** A build freezes no removal: the extension runs again at each start, alone. */
    @ParameterizedTest
    @EnumSource
    void aRemovedBindingNoLongerBindsItsMethod(Extensions extensions) {
        assertEquals(List.of("high:one", "high:replaced", "traced:kept"), intercepted(extensions, Removed.class,
                bean -> {
                    bean.one();
                    bean.all();
                    bean.replaced();
                    bean.kept();
                }, Unbind.class));
    }

    /** Whichever runs first: frozen, what the earlier one added is restored after the other one ran. */
    @ParameterizedTest
    @EnumSource
    void aRemovalLeavesTheBindingAnotherExtensionAdded(Extensions extensions) {
        assertEquals(List.of("high:both", "traced:source"), intercepted(extensions, SourceAndAdded.class, bean -> {
            bean.both();
            bean.source();
        }, BindBoth.class, UnbindSource.class));
    }

    @ParameterizedTest
    @EnumSource(value = Extensions.class, names = "AT_START")
    void aBindingTheSourceDeclaresOnAConstructorInterceptsTheConstruction(Extensions extensions) {
        assertEquals(List.of("constructor"), intercepted(extensions, DeclaredConstructor.class,
                DeclaredConstructor::plain));
    }

    @ParameterizedTest
    @EnumSource
    void aBindingAnExtensionAddsToAConstructorInterceptsTheConstructionOnly(Extensions extensions) {
        assertEquals(List.of("constructor"), intercepted(extensions, EnhancedConstructor.class,
                EnhancedConstructor::plain, BindConstructor.class));
    }

    @Test
    void theStartNamesTheMethodAnExtensionBoundOnAFinalClass() {
        VaubanContainerBuilder deployment = deployment(output, FinalBean.class, BindFinalBean.class);
        DeploymentException failure = assertThrows(DeploymentException.class, deployment::build);
        assertTrue(failure.getMessage().contains("the method-level interceptor binding @" + Traced.class.getName()
                + " of " + FinalBean.class.getName() + ".traced()"), failure.getMessage());
    }

    @ParameterizedTest
    @EnumSource
    void aBindingTypeAnExtensionDeclaresBindsTheMethodItIsAddedTo(Extensions extensions) {
        assertEquals(List.of("custom:traced"), intercepted(extensions, Enhanced.class,
                EnhancedMethodBindingTest::callBoth, CustomInterceptor.class, BindCustom.class));
    }
}
