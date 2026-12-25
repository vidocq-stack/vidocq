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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.vauban.api.ClientProxies;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.ManagedExecutorDefinition;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorDefinition;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.concurrent.ManagedThreadFactoryDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.lang.model.AnnotationMember;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.ScannedClasses;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * H4 (PLAN.md): the build compatible extension that wires Huygens into a CDI
 * container — the default managed resources as injectable beans, the
 * {@code @Asynchronous} interceptor, and the definition annotations
 * ({@code @ManagedExecutorDefinition}, {@code @ManagedScheduledExecutorDefinition},
 * {@code @ContextServiceDefinition}, {@code @ManagedThreadFactoryDefinition}). It lives
 * in this engine adapter until the
 * Vidocq runtime extension of Huygens exists (decision D6), and moves to that
 * extension's {@code -codegen} bundle when it is written.
 *
 * <p>The default resources and each definition with qualifiers are synthetic
 * {@code @ApplicationScoped} beans typed by their spec interface, so an application
 * injects them with a plain {@code @Inject} (plus the definition's qualifiers).
 * {@link ClientProxies} lists the four interfaces: Vauban's annotation processor
 * generates their client proxies at build time, and no call ever goes through a
 * runtime {@code java.lang.reflect.Proxy}.
 *
 * <p>What the engine does not implement yet is refused loudly at build rather than
 * ignored: executor tuning attributes ({@code maxAsync}, {@code hungTaskThreshold}),
 * named {@code context} references (JNDI binding arrives with H5, decision D5), and
 * a context type present in several of {@code propagated}/{@code cleared}/{@code unchanged}.
 * A definition without qualifiers is JNDI-only per the spec and produces no CDI bean
 * yet (D5). The {@code virtual} attribute is accepted: the engine runs on virtual
 * threads by design (H1).
 *
 * <p>Listed in {@code META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension}
 * for the class path, and in {@code module-info} ({@code provides}) for the module path.
 */
@ClientProxies({ManagedExecutorService.class, ManagedScheduledExecutorService.class, ContextService.class,
        ManagedThreadFactory.class})
public final class HuygensCdiExtension implements BuildCompatibleExtension {

    /** A definition annotation read on a deployment class, with its origin for messages. */
    private record Declared(String origin, AnnotationInfo definition) {
    }

    /** Definition attribute names, repeated in the refusal messages. */
    private static final String MAX_ASYNC = "maxAsync";
    private static final String HUNG_TASK_THRESHOLD = "hungTaskThreshold";
    private static final String CONTEXT = "context";
    private static final String DEFAULT_CONTEXT = "java:comp/DefaultContextService";
    private static final String VIRTUAL = "virtual";
    private static final String PRIORITY = "priority";

    private final List<Declared> executorDefinitions = new ArrayList<>();
    private final List<Declared> scheduledDefinitions = new ArrayList<>();
    private final List<Declared> contextDefinitions = new ArrayList<>();
    private final List<Declared> threadFactoryDefinitions = new ArrayList<>();

    @Discovery
    public void registerAsynchronousInterceptor(ScannedClasses scanned) {
        // The interceptor ships in this jar: indexing it makes the container apply it
        // to every @Asynchronous method (pattern: MansartTransactionsExtension).
        scanned.add("io.vidocq.huygens.cdi.vauban.HuygensAsynchronousInterceptor");
    }

    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = {ManagedExecutorDefinition.class, ManagedExecutorDefinition.List.class})
    public void collectExecutorDefinitions(ClassInfo declaring) {
        collect(declaring, ManagedExecutorDefinition.class, executorDefinitions);
    }

    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = {ManagedScheduledExecutorDefinition.class, ManagedScheduledExecutorDefinition.List.class})
    public void collectScheduledDefinitions(ClassInfo declaring) {
        collect(declaring, ManagedScheduledExecutorDefinition.class, scheduledDefinitions);
    }

    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = {ContextServiceDefinition.class, ContextServiceDefinition.List.class})
    public void collectContextDefinitions(ClassInfo declaring) {
        collect(declaring, ContextServiceDefinition.class, contextDefinitions);
    }

    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = {ManagedThreadFactoryDefinition.class, ManagedThreadFactoryDefinition.List.class})
    public void collectThreadFactoryDefinitions(ClassInfo declaring) {
        collect(declaring, ManagedThreadFactoryDefinition.class, threadFactoryDefinitions);
    }

    /** The definition is repeatable: one annotation, or several held by the container annotation. */
    private static void collect(ClassInfo declaring, Class<? extends Annotation> definition, List<Declared> out) {
        for (AnnotationInfo annotation : declaring.annotations()) {
            String name = annotation.name().replace('$', '.');
            if (name.equals(definition.getCanonicalName())) {
                out.add(new Declared(declaring.name(), annotation));
            } else if (name.equals(definition.getCanonicalName() + ".List")) {
                for (AnnotationMember repeated : annotation.member("value").asArray()) {
                    out.add(new Declared(declaring.name(), repeated.asNestedAnnotation()));
                }
            }
        }
    }

    @Synthesis
    public void synthesizeDefaultResources(SyntheticComponents components) {
        components.addBean(ManagedExecutorService.class)
                .type(ManagedExecutorService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultManagedExecutorServiceCreator.class)
                .disposeWith(ManagedExecutorServiceDisposer.class);
        components.addBean(ManagedScheduledExecutorService.class)
                .type(ManagedScheduledExecutorService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultManagedScheduledExecutorServiceCreator.class)
                .disposeWith(ManagedScheduledExecutorServiceDisposer.class);
        components.addBean(ContextService.class)
                .type(ContextService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultContextServiceCreator.class);
        components.addBean(ManagedThreadFactory.class)
                .type(ManagedThreadFactory.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultManagedThreadFactoryCreator.class)
                .disposeWith(ManagedThreadFactoryDisposer.class);
        synthesizeDefinitions(components);
    }

    private void synthesizeDefinitions(SyntheticComponents components) {
        synthesizeExecutorDefinitions(components);
        synthesizeScheduledDefinitions(components);
        synthesizeContextDefinitions(components);
        synthesizeThreadFactoryDefinitions(components);
    }

    private void synthesizeExecutorDefinitions(SyntheticComponents components) {
        for (Declared declared : executorDefinitions) {
            refuseUnsupportedExecutorAttributes(declared, "ManagedExecutorDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            if (qualifiers.isEmpty()) {
                continue; // JNDI-only per the spec: no CDI bean until the binding arrives (H5, D5)
            }
            var builder = components.addBean(ManagedExecutorService.class)
                    .type(ManagedExecutorService.class)
                    .scope(ApplicationScoped.class)
                    .createWith(DefinedManagedExecutorServiceCreator.class)
                    .disposeWith(ManagedExecutorServiceDisposer.class);
            for (String qualifier : qualifiers) {
                builder.qualifier(loadQualifier(qualifier, declared.origin()));
            }
        }
    }

    private void synthesizeScheduledDefinitions(SyntheticComponents components) {
        for (Declared declared : scheduledDefinitions) {
            refuseUnsupportedExecutorAttributes(declared, "ManagedScheduledExecutorDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            if (qualifiers.isEmpty()) {
                continue;
            }
            var builder = components.addBean(ManagedScheduledExecutorService.class)
                    .type(ManagedScheduledExecutorService.class)
                    .scope(ApplicationScoped.class)
                    .createWith(DefinedManagedScheduledExecutorServiceCreator.class)
                    .disposeWith(ManagedScheduledExecutorServiceDisposer.class);
            for (String qualifier : qualifiers) {
                builder.qualifier(loadQualifier(qualifier, declared.origin()));
            }
        }
    }

    private void synthesizeContextDefinitions(SyntheticComponents components) {
        for (Declared declared : contextDefinitions) {
            List<String> qualifiers = qualifierNames(declared.definition());
            if (qualifiers.isEmpty()) {
                continue;
            }
            Set<String> propagated = stringSet(declared.definition(), "propagated",
                    Set.of(ContextServiceDefinition.ALL_REMAINING));
            Set<String> cleared = stringSet(declared.definition(), "cleared",
                    Set.of(ContextServiceDefinition.TRANSACTION));
            Set<String> unchanged = stringSet(declared.definition(), "unchanged", Set.of());
            refuseOverlap(propagated, cleared, unchanged, declared.origin());
            var builder = components.addBean(ContextService.class)
                    .type(ContextService.class)
                    .scope(ApplicationScoped.class)
                    .withParam("propagated", propagated.toArray(String[]::new))
                    .withParam("cleared", cleared.toArray(String[]::new))
                    .withParam("unchanged", unchanged.toArray(String[]::new))
                    .createWith(DefinedContextServiceCreator.class);
            for (String qualifier : qualifiers) {
                builder.qualifier(loadQualifier(qualifier, declared.origin()));
            }
        }
    }

    private void synthesizeThreadFactoryDefinitions(SyntheticComponents components) {
        for (Declared declared : threadFactoryDefinitions) {
            refuseUnsupportedThreadFactoryAttributes(declared);
            List<String> qualifiers = qualifierNames(declared.definition());
            if (qualifiers.isEmpty()) {
                continue; // JNDI-only per the spec: no CDI bean until the binding arrives (D5)
            }
            boolean virtual = declared.definition().hasMember(VIRTUAL)
                    && declared.definition().member(VIRTUAL).asBoolean();
            int priority = declared.definition().hasMember(PRIORITY)
                    ? declared.definition().member(PRIORITY).asInt() : Thread.NORM_PRIORITY;
            var builder = components.addBean(ManagedThreadFactory.class)
                    .type(ManagedThreadFactory.class)
                    .scope(ApplicationScoped.class)
                    .withParam(VIRTUAL, Boolean.toString(virtual))
                    .withParam(PRIORITY, Integer.toString(priority))
                    .createWith(DefinedManagedThreadFactoryCreator.class)
                    .disposeWith(ManagedThreadFactoryDisposer.class);
            for (String qualifier : qualifiers) {
                builder.qualifier(loadQualifier(qualifier, declared.origin()));
            }
        }
    }

    /** The qualifier classes of a definition — an empty list means JNDI-only (spec javadoc). */
    private static List<String> qualifierNames(AnnotationInfo definition) {
        if (!definition.hasMember("qualifiers")) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (AnnotationMember member : definition.member("qualifiers").asArray()) {
            names.add(member.asType().asClass().declaration().name());
        }
        return names;
    }

    private static Set<String> stringSet(AnnotationInfo definition, String member, Set<String> defaultValue) {
        if (!definition.hasMember(member)) {
            return defaultValue;
        }
        Set<String> values = new LinkedHashSet<>();
        for (AnnotationMember value : definition.member(member).asArray()) {
            values.add(value.asString());
        }
        return values;
    }

    /**
     * Fails the deployment of a thread factory definition asking for what the engine does
     * not implement yet or cannot honor: a named {@code context} reference (the JNDI
     * binding arrives with the runtime extension, decision D5) or a {@code priority}
     * outside the thread range.
     */
    private static void refuseUnsupportedThreadFactoryAttributes(Declared declared) {
        AnnotationInfo definition = declared.definition();
        List<String> problems = new ArrayList<>();
        if (definition.hasMember(CONTEXT)) {
            String context = definition.member(CONTEXT).asString();
            if (!context.equals(DEFAULT_CONTEXT)) {
                problems.add(CONTEXT + "=" + context
                        + " (named context references arrive with the JNDI binding, PLAN.md H5)");
            }
        }
        if (definition.hasMember(PRIORITY)) {
            int priority = definition.member(PRIORITY).asInt();
            if (priority < Thread.MIN_PRIORITY || priority > Thread.MAX_PRIORITY) {
                problems.add(PRIORITY + "=" + priority + " outside [" + Thread.MIN_PRIORITY + ", "
                        + Thread.MAX_PRIORITY + "]");
            }
        }
        if (!problems.isEmpty()) {
            throw new DeploymentException("Huygens refuses these @ManagedThreadFactoryDefinition attributes: "
                    + String.join(", ", problems) + " (defined on " + declared.origin() + ")");
        }
    }

    /**
     * Fails the deployment of a definition asking for what the engine does not
     * implement yet: ignoring the attribute would run the resource with the wrong
     * semantics and nothing would say why (pattern: KerckhoffsExtension).
     */
    private static void refuseUnsupportedExecutorAttributes(Declared declared, String kind) {
        AnnotationInfo definition = declared.definition();
        List<String> problems = new ArrayList<>();
        if (definition.hasMember(MAX_ASYNC)) {
            int maxAsync = definition.member(MAX_ASYNC).asInt();
            if (maxAsync != -1) {
                problems.add(MAX_ASYNC + "=" + maxAsync);
            }
        }
        if (definition.hasMember(HUNG_TASK_THRESHOLD)) {
            long hungTaskThreshold = definition.member(HUNG_TASK_THRESHOLD).asLong();
            if (hungTaskThreshold != -1) {
                problems.add(HUNG_TASK_THRESHOLD + "=" + hungTaskThreshold);
            }
        }
        if (definition.hasMember(CONTEXT)) {
            String context = definition.member(CONTEXT).asString();
            if (!context.equals(DEFAULT_CONTEXT)) {
                problems.add(CONTEXT + "=" + context
                        + " (named context references arrive with the JNDI binding, PLAN.md H5)");
            }
        }
        if (!problems.isEmpty()) {
            throw new DeploymentException("Huygens does not implement these @" + kind + " attributes yet, remove them: "
                    + String.join(", ", problems) + " (defined on " + declared.origin() + ")");
        }
    }

    /** A context type in several lists is an error that prevents the creation (spec javadoc). */
    private static void refuseOverlap(Set<String> propagated, Set<String> cleared, Set<String> unchanged, String origin) {
        Set<String> seen = new LinkedHashSet<>();
        for (Set<String> list : List.of(propagated, cleared, unchanged)) {
            for (String type : list) {
                if (!seen.add(type)) {
                    throw new DeploymentException("context type '" + type
                            + "' appears in several of propagated/cleared/unchanged (defined on " + origin + ")");
                }
            }
        }
    }

    /**
     * Loads a qualifier annotation class of the deployment. The container sets the
     * thread context class loader to the deployment loader while the extension cycle
     * runs (at start and at build alike), so the application's own qualifiers resolve.
     */
    private static Class<? extends Annotation> loadQualifier(String className, String origin) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = HuygensCdiExtension.class.getClassLoader();
        }
        try {
            Class<?> loaded = Class.forName(className, false, loader);
            if (!loaded.isAnnotation()) {
                throw new DeploymentException("qualifier " + className + " of a definition on " + origin
                        + " is not an annotation");
            }
            return loaded.asSubclass(Annotation.class);
        } catch (ClassNotFoundException e) {
            throw new DeploymentException("qualifier " + className + " of a definition on " + origin
                    + " cannot be loaded", e);
        }
    }
}
