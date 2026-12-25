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
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilder;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.MetaAnnotations;
import jakarta.enterprise.inject.build.compatible.spi.ScannedClasses;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanBuilder;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.inject.Singleton;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 * and a context type present in several of {@code propagated}/{@code cleared}/{@code unchanged}.
 * A {@code context} attribute that names another {@code @ContextServiceDefinition} of
 * the deployment is resolved at build: the resource captures with that definition's
 * lists (PLAN.md point 2); a name no definition has stops the deployment. A definition
 * without qualifiers is JNDI-only per the spec: its bean carries the internal
 * {@link HuygensBinding} qualifier of its name, which no injection point can match,
 * and a naming service binds the name to it (point 2). The {@code virtual} attribute
 * is accepted: the engine runs on virtual threads by design (H1).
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

    /** The propagated/cleared/unchanged lists of a context definition, resolved at build. */
    private record ContextLists(Set<String> propagated, Set<String> cleared, Set<String> unchanged) {
    }

    /** A definition synthesized into a bean, recorded for the naming service (point 2). */
    private record Defined(String name, String kind, List<String> qualifiers) {
    }

    /** Definition attribute names, repeated in the refusal messages. */
    private static final String MAX_ASYNC = "maxAsync";
    private static final String HUNG_TASK_THRESHOLD = "hungTaskThreshold";
    private static final String CONTEXT = "context";
    private static final String DEFAULT_CONTEXT = "java:comp/DefaultContextService";
    private static final String VIRTUAL = "virtual";
    private static final String PRIORITY = "priority";
    private static final String PROPAGATED = "propagated";
    private static final String CLEARED = "cleared";
    private static final String UNCHANGED = "unchanged";

    private final List<Declared> executorDefinitions = new ArrayList<>();
    private final List<Declared> scheduledDefinitions = new ArrayList<>();
    private final List<Declared> contextDefinitions = new ArrayList<>();
    private final List<Declared> threadFactoryDefinitions = new ArrayList<>();
    private final List<Defined> defined = new ArrayList<>();

    /**
     * The internal binding qualifier lives in this jar, which a container need not
     * index: without this declaration it would not know {@link HuygensBinding} is a
     * qualifier, and would resolve the JNDI-only definitions' beans as {@code @Default}
     * (pattern: NoetherPersistenceExtension).
     */
    @Discovery
    public void bindingQualifier(MetaAnnotations meta) {
        meta.addQualifier(HuygensBinding.class);
    }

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
        Map<String, ContextLists> contexts = contextTreatments();
        synthesizeExecutorDefinitions(components, contexts);
        synthesizeScheduledDefinitions(components, contexts);
        synthesizeContextDefinitions(components, contexts);
        synthesizeThreadFactoryDefinitions(components, contexts);
        if (!defined.isEmpty()) {
            // One listing per deployment that declares definitions, for the naming
            // service that binds their names (pattern: NoetherPersistenceExtension).
            // Strings only, so the freeze serializes them.
            List<Defined> sorted = defined.stream().sorted(Comparator.comparing(Defined::name)).toList();
            components.addBean(HuygensDefinitions.class).type(HuygensDefinitions.class)
                    .scope(Singleton.class)
                    .withParam(HuygensDefinitionsCreator.NAMES,
                            sorted.stream().map(Defined::name).toArray(String[]::new))
                    .withParam(HuygensDefinitionsCreator.KINDS,
                            sorted.stream().map(Defined::kind).toArray(String[]::new))
                    .withParam(HuygensDefinitionsCreator.QUALIFIERS,
                            sorted.stream().map(d -> String.join(",", d.qualifiers())).toArray(String[]::new))
                    .createWith(HuygensDefinitionsCreator.class);
        }
    }

    /**
     * The treatments of each {@code @ContextServiceDefinition} of the deployment, by
     * name: what the {@code context} attribute of another definition resolves to
     * (PLAN.md point 2). The annotation defaults apply ({@code propagated} is
     * {@code Remaining}, {@code cleared} is {@code Transaction}).
     */
    private Map<String, ContextLists> contextTreatments() {
        Map<String, ContextLists> byName = new LinkedHashMap<>();
        for (Declared declared : contextDefinitions) {
            AnnotationInfo definition = declared.definition();
            if (!definition.hasMember("name")) {
                throw new DeploymentException("@ContextServiceDefinition without a name, defined on "
                        + declared.origin());
            }
            Set<String> propagated = stringSet(definition, PROPAGATED,
                    Set.of(ContextServiceDefinition.ALL_REMAINING));
            Set<String> cleared = stringSet(definition, CLEARED, Set.of(ContextServiceDefinition.TRANSACTION));
            Set<String> unchanged = stringSet(definition, UNCHANGED, Set.of());
            refuseOverlap(propagated, cleared, unchanged, declared.origin());
            byName.put(definition.member("name").asString(), new ContextLists(propagated, cleared, unchanged));
        }
        return byName;
    }

    /**
     * The treatments a definition's {@code context} attribute asks for (PLAN.md point 2):
     * the all-propagated capture for the default reference
     * ({@code java:comp/DefaultContextService}), the lists of the named context
     * definition, or a refusal when no definition of the deployment has that name.
     */
    private static ContextLists resolveContext(Declared declared, Map<String, ContextLists> contexts) {
        String reference = declared.definition().hasMember(CONTEXT)
                ? declared.definition().member(CONTEXT).asString() : DEFAULT_CONTEXT;
        if (reference.equals(DEFAULT_CONTEXT)) {
            return new ContextLists(Set.of(ContextServiceDefinition.ALL_REMAINING), Set.of(), Set.of());
        }
        ContextLists lists = contexts.get(reference);
        if (lists == null) {
            throw new DeploymentException("Huygens cannot resolve the context reference '" + reference
                    + "' of the definition on " + declared.origin()
                    + ": no @ContextServiceDefinition of this deployment has that name");
        }
        return lists;
    }

    private void synthesizeExecutorDefinitions(SyntheticComponents components, Map<String, ContextLists> contexts) {
        for (Declared declared : executorDefinitions) {
            refuseUnsupportedExecutorAttributes(declared, "ManagedExecutorDefinition");
            ContextLists context = resolveContext(declared, contexts);
            String name = definitionName(declared, "ManagedExecutorDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            var builder = components.addBean(ManagedExecutorService.class)
                    .type(ManagedExecutorService.class)
                    .scope(ApplicationScoped.class)
                    .withParam(PROPAGATED, context.propagated().toArray(String[]::new))
                    .withParam(CLEARED, context.cleared().toArray(String[]::new))
                    .withParam(UNCHANGED, context.unchanged().toArray(String[]::new))
                    .createWith(DefinedManagedExecutorServiceCreator.class)
                    .disposeWith(ManagedExecutorServiceDisposer.class);
            qualify(builder, declared, name, qualifiers);
            defined.add(new Defined(name, HuygensDefinitionsCreator.EXECUTOR, qualifiers));
        }
    }

    private void synthesizeScheduledDefinitions(SyntheticComponents components, Map<String, ContextLists> contexts) {
        for (Declared declared : scheduledDefinitions) {
            refuseUnsupportedExecutorAttributes(declared, "ManagedScheduledExecutorDefinition");
            ContextLists context = resolveContext(declared, contexts);
            String name = definitionName(declared, "ManagedScheduledExecutorDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            var builder = components.addBean(ManagedScheduledExecutorService.class)
                    .type(ManagedScheduledExecutorService.class)
                    .scope(ApplicationScoped.class)
                    .withParam(PROPAGATED, context.propagated().toArray(String[]::new))
                    .withParam(CLEARED, context.cleared().toArray(String[]::new))
                    .withParam(UNCHANGED, context.unchanged().toArray(String[]::new))
                    .createWith(DefinedManagedScheduledExecutorServiceCreator.class)
                    .disposeWith(ManagedScheduledExecutorServiceDisposer.class);
            qualify(builder, declared, name, qualifiers);
            defined.add(new Defined(name, HuygensDefinitionsCreator.SCHEDULED, qualifiers));
        }
    }

    private void synthesizeContextDefinitions(SyntheticComponents components, Map<String, ContextLists> contexts) {
        for (Declared declared : contextDefinitions) {
            String name = definitionName(declared, "ContextServiceDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            ContextLists lists = contexts.get(name);
            Set<String> propagated = lists.propagated();
            Set<String> cleared = lists.cleared();
            Set<String> unchanged = lists.unchanged();
            var builder = components.addBean(ContextService.class)
                    .type(ContextService.class)
                    .scope(ApplicationScoped.class)
                    .withParam(PROPAGATED, propagated.toArray(String[]::new))
                    .withParam(CLEARED, cleared.toArray(String[]::new))
                    .withParam(UNCHANGED, unchanged.toArray(String[]::new))
                    .createWith(DefinedContextServiceCreator.class);
            qualify(builder, declared, name, qualifiers);
            defined.add(new Defined(name, HuygensDefinitionsCreator.CONTEXT, qualifiers));
        }
    }

    private void synthesizeThreadFactoryDefinitions(SyntheticComponents components,
            Map<String, ContextLists> contexts) {
        for (Declared declared : threadFactoryDefinitions) {
            refuseUnsupportedThreadFactoryAttributes(declared);
            ContextLists context = resolveContext(declared, contexts);
            String name = definitionName(declared, "ManagedThreadFactoryDefinition");
            List<String> qualifiers = qualifierNames(declared.definition());
            boolean virtual = declared.definition().hasMember(VIRTUAL)
                    && declared.definition().member(VIRTUAL).asBoolean();
            int priority = declared.definition().hasMember(PRIORITY)
                    ? declared.definition().member(PRIORITY).asInt() : Thread.NORM_PRIORITY;
            var builder = components.addBean(ManagedThreadFactory.class)
                    .type(ManagedThreadFactory.class)
                    .scope(ApplicationScoped.class)
                    .withParam(VIRTUAL, Boolean.toString(virtual))
                    .withParam(PRIORITY, Integer.toString(priority))
                    .withParam(PROPAGATED, context.propagated().toArray(String[]::new))
                    .withParam(CLEARED, context.cleared().toArray(String[]::new))
                    .withParam(UNCHANGED, context.unchanged().toArray(String[]::new))
                    .createWith(DefinedManagedThreadFactoryCreator.class)
                    .disposeWith(ManagedThreadFactoryDisposer.class);
            qualify(builder, declared, name, qualifiers);
            defined.add(new Defined(name, HuygensDefinitionsCreator.THREAD_FACTORY, qualifiers));
        }
    }

    /** The mandatory JNDI name of a definition. */
    private static String definitionName(Declared declared, String kind) {
        if (!declared.definition().hasMember("name")) {
            throw new DeploymentException("@" + kind + " without a name, defined on " + declared.origin());
        }
        return declared.definition().member("name").asString();
    }

    /**
     * The qualifiers of a definition's bean: its own qualifiers, or — when it has
     * none, JNDI-only per the spec — the internal {@link HuygensBinding} of its name,
     * which no application injection point can match but a naming service can bind
     * the name to (PLAN.md point 2).
     */
    private static void qualify(SyntheticBeanBuilder<?> builder, Declared declared, String name,
            List<String> qualifiers) {
        if (qualifiers.isEmpty()) {
            builder.qualifier(AnnotationBuilder.of(HuygensBinding.class).value(name).build());
            return;
        }
        for (String qualifier : qualifiers) {
            builder.qualifier(loadQualifier(qualifier, declared.origin()));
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
     * Fails the deployment of a thread factory definition asking for what the engine
     * cannot honor: a {@code priority} outside the thread range.
     */
    private static void refuseUnsupportedThreadFactoryAttributes(Declared declared) {
        AnnotationInfo definition = declared.definition();
        List<String> problems = new ArrayList<>();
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
