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

import io.vidocq.jakartaee.vauban.core.BeanFactory;
import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.QualifierInstance;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import jakarta.enterprise.context.spi.CreationalContext;

import java.lang.annotation.Annotation;
import java.util.List;
import java.util.Map;

/**
 * Registration of synthetic components into the container's descriptor/factory maps:
 * {@code @Synthesis} beans and observers produced at runtime by the BCE pipeline, and
 * their APT-frozen counterparts read back from
 * {@code META-INF/vauban-synthetic-metadata.properties}. Extracted from
 * {@link VaubanContainerBuilder} (which stays the facade — its {@code build()} passes
 * the mutable target collections in).
 */
final class SyntheticComponentRegistrar {

    private SyntheticComponentRegistrar() {
    }

    /** The metadata the processor wrote in each archive of the deployment. */
    static List<java.util.Properties> archiveMetadata(ClassLoader cl) {
        var metadata = new java.util.ArrayList<java.util.Properties>();
        try {
            var urls = cl.getResources(io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer.METADATA_PATH);
            while (urls.hasMoreElements()) {
                readMetadataResource(urls.nextElement()).ifPresent(metadata::add);
            }
        } catch (java.io.IOException _) {
            // No metadata file or read error — skip
        }
        return metadata;
    }

    private static java.util.Optional<java.util.Properties> readMetadataResource(java.net.URL url) {
        try (var is = OwnedResourceReads.open(url)) {
            var props = new java.util.Properties();
            props.load(new java.io.InputStreamReader(is, java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Optional.of(props);
        } catch (java.io.IOException _) {
            // unreadable resource — skip
            return java.util.Optional.empty();
        }
    }

    /**
     * Registers the synthetic beans and observers {@code props} describes, in the form
     * {@link io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer} writes: the metadata of an archive, or
     * the synthetic components of a deployment whose extensions the build froze.
     *
     * @param running the names of the extensions that run at this start: the processor recorded what some of them
     *                registered too, which stands only where they do not run (BUG-20261205-72)
     */
    @SuppressWarnings("java:S107") // package-private: one argument per registry of the container being built
    static void registerSyntheticMetadata(java.util.Properties props, ClassLoader cl,
                                          List<BeanDescriptor> descriptors,
                                          Map<DotName, BeanFactory<?>> factories,
                                          Map<DotName, java.util.function.BiConsumer<Object, CreationalContext<?>>> syntheticDisposers,
                                          SyntheticObservers observers,
                                          java.util.Set<String> seenSyntheticSignatures,
                                          java.util.Set<String> running) {
        for (var synDesc : io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer.readBeans(props, running)) {
            registerAptBean(synDesc, cl, descriptors, factories, syntheticDisposers, seenSyntheticSignatures);
        }
        var recorded = new java.util.ArrayList<io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder<?>>();
        for (var synDesc : io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer.readObservers(props, running)) {
            readAptObserver(synDesc, cl).ifPresent(recorded::add);
        }
        observers.addAll(recorded);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void registerAptBean(io.vidocq.jakartaee.vauban.core.extensions.SyntheticBeanDescriptor synDesc,
                                        ClassLoader cl,
                                        List<BeanDescriptor> descriptors,
                                        Map<DotName, BeanFactory<?>> factories,
                                        Map<DotName, java.util.function.BiConsumer<Object, CreationalContext<?>>> syntheticDisposers,
                                        java.util.Set<String> seenSyntheticSignatures) {
        try {
            var beanClass = Class.forName(synDesc.beanClassName(), false, cl);
            var builder = new io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticBeanBuilder(beanClass);

            if (synDesc.creatorClassName() != null) {
                builder.createWith(Class.forName(synDesc.creatorClassName(), false, cl));
            }
            if (synDesc.disposerClassName() != null) {
                builder.disposeWith(Class.forName(synDesc.disposerClassName(), false, cl));
            }
            if (synDesc.scopeAnnotation() != null) {
                builder.scope(Class.forName(synDesc.scopeAnnotation(), false, cl));
            }
            for (var typeName : synDesc.types()) {
                resolveOptionalClass(typeName, cl, builder::type);
            }
            for (var genericType : synDesc.genericTypes()) {
                builder.indexType(genericType);
            }
            for (var qualifier : synDesc.qualifierAnnotations()) {
                qualifierInstance(qualifier, cl).ifPresent(builder::qualifier);
            }
            if (synDesc.name() != null) builder.name(synDesc.name());
            builder.alternative(synDesc.alternative());
            if (synDesc.priorityDeclared()) {
                builder.priority(synDesc.priority());
            }

            applyParams(builder.getParams(), synDesc.params(), cl, "synthetic bean " + synDesc.beanClassName());

            registerSyntheticBean(builder, descriptors, factories, syntheticDisposers, seenSyntheticSignatures);
        } catch (ClassNotFoundException _) {
            // Synthetic bean class not found — skip
        }
    }

    /** The observer {@code synDesc} describes; empty when a class of it is not there. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static java.util.Optional<io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder<?>> readAptObserver(
            io.vidocq.jakartaee.vauban.core.extensions.SyntheticObserverDescriptor synDesc, ClassLoader cl) {
        try {
            var builder = observerBuilder(synDesc, cl);
            if (synDesc.observerClassName() != null) {
                builder.observeWith(Class.forName(synDesc.observerClassName(), false, cl));
            }
            for (var qualifier : synDesc.qualifierAnnotations()) {
                qualifierInstance(qualifier, cl).ifPresent(builder::qualifier);
            }
            builder.priority(synDesc.priority());
            builder.async(synDesc.async());
            builder.transactionPhase(synDesc.transactionPhase());
            applyParams(builder.getParams(), synDesc.params(), cl,
                    "synthetic observer of " + synDesc.eventTypeName());

            return java.util.Optional.of(builder);
        } catch (ClassNotFoundException _) {
            // Synthetic observer class not found — skip
            return java.util.Optional.empty();
        }
    }

    /**
     * A builder for the observed type the metadata records: a class, loaded as before, or a generic or array type in
     * the notation the build writes, whose classes the observer resolution loads by name (VAU-OBS-005). A type the
     * boot cannot read fails the deployment, rather than losing the observer without a word.
     *
     * @throws ClassNotFoundException when the observed class is not there
     */
    @SuppressWarnings("rawtypes")
    private static io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder observerBuilder(
            io.vidocq.jakartaee.vauban.core.extensions.SyntheticObserverDescriptor synDesc, ClassLoader cl)
            throws ClassNotFoundException {
        TypeInfo eventType;
        try {
            eventType = synDesc.eventTypeInfo();
        } catch (IllegalArgumentException e) {
            throw new jakarta.enterprise.inject.spi.DeploymentException(
                    "synthetic observer of " + synDesc.eventTypeName() + ": " + e.getMessage(), e);
        }
        if (eventType instanceof TypeInfo.ClassType) {
            return new io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder<>(
                    Class.forName(synDesc.eventTypeName(), false, cl));
        }
        return new io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder<>(eventType);
    }

    /**
     * The qualifier the build recorded, member values included: the synthetic bean or observer answers the
     * injection points and events that name those values, and no other (BUG-20261111-01). Empty when the
     * qualifier type is not on this class path, as a type of a partial class path is skipped.
     */
    private static java.util.Optional<Annotation> qualifierInstance(
            io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo qualifier, ClassLoader cl) {
        return io.vidocq.jakartaee.vauban.core.annotation.AnnotationInstances.typeNamed(qualifier.name().value(), cl)
                .map(type -> io.vidocq.jakartaee.vauban.core.annotation.AnnotationInstances.create(type, qualifier, cl));
    }

    private static void resolveOptionalClass(String fqn, ClassLoader cl, java.util.function.Consumer<Class<?>> sink) {
        try {
            sink.accept(Class.forName(fqn, false, cl));
        } catch (ClassNotFoundException _) {
            // silently skip: classpath partial, JAR may not include this class
        }
    }

    /**
     * Every param the build wrote, read back as the type its creator or observer looks it up with. A
     * param that names a class this boot cannot load fails the deployment: dropping it would hand the
     * creator {@code null} without a word (BUG-20261008-02).
     */
    private static void applyParams(Map<String, Object> target, Map<String, String> encoded, ClassLoader cl,
                                    String owner) {
        for (var entry : encoded.entrySet()) {
            try {
                target.put(entry.getKey(),
                        io.vidocq.jakartaee.vauban.core.extensions.SyntheticParamCodec.decode(entry.getValue(), cl));
            } catch (IllegalArgumentException e) {
                throw new jakarta.enterprise.inject.spi.DeploymentException(
                        owner + ", param '" + entry.getKey() + "': " + e.getMessage(), e);
            }
        }
    }

    static ObserverDescriptor buildSyntheticObserver(
            io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder<?> synObs) {
        // With their member values: a synthetic observer qualified @Channel("alpha") observes that
        // event and no other (BUG-20260914-15).
        var qualifiers = new java.util.ArrayList<QualifierInstance>();
        for (var q : synObs.getQualifiers()) {
            qualifiers.add(QualifierInstance.from(q));
        }

        var observerClass = synObs.getObserverClass();

        return new ObserverDescriptor(
                DotName.of(observerClass.getName()),
                "observe",
                synObs.getEventTypeInfo(),
                qualifiers,
                synObs.isAsync(),
                synObs.getPriority(),
                "ALWAYS",
                synObs.getTransactionPhase().name(),
                syntheticObserverInvoker(observerClass, synObs.getParams())
        );
    }

    /**
     * Calls a new instance of the synthetic observer class with the event, its metadata and the
     * parameters the build compatible extension gave.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static java.util.function.BiConsumer<Object, java.lang.annotation.Annotation[]> syntheticObserverInvoker(
            Class<? extends jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver<?>> observerClass,
            Map<String, Object> params) {
        return (event, eventQualifiers) -> {
            try {
                var observer = observerClass.getDeclaredConstructor().newInstance();
                var vaubanParams = new io.vidocq.jakartaee.vauban.core.extensions.VaubanParameters(params);
                var metadata = new jakarta.enterprise.inject.spi.EventMetadata() {
                    @Override public java.util.Set<java.lang.annotation.Annotation> getQualifiers() {
                        var qs = new java.util.LinkedHashSet<java.lang.annotation.Annotation>();
                        if (eventQualifiers != null) {
                            java.util.Collections.addAll(qs, eventQualifiers);
                        }
                        qs.add(jakarta.enterprise.inject.Any.Literal.INSTANCE);
                        return java.util.Set.copyOf(qs);
                    }
                    @Override public jakarta.enterprise.inject.spi.InjectionPoint getInjectionPoint() { return null; }
                    @Override public java.lang.reflect.Type getType() { return event.getClass(); }
                };
                var eventContext = new jakarta.enterprise.inject.spi.EventContext() {
                    @Override public Object getEvent() { return event; }
                    @Override public jakarta.enterprise.inject.spi.EventMetadata getMetadata() { return metadata; }
                };
                observer.observe(eventContext, vaubanParams);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new jakarta.enterprise.event.ObserverException("Synthetic observer failed", e);
            }
        };
    }

    /**
     * Full identity of a synthetic bean registration: bean class, bean types,
     * qualifiers, scope, name, creator and creation parameters. Two builders with
     * the same signature register indistinguishable beans.
     */
    static String syntheticSignature(
            io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticBeanBuilder<?> synBean) {
        var types = new java.util.TreeSet<String>();
        for (var type : synBean.getTypes()) {
            types.add(type.getTypeName());
        }
        // Same notation for a type given as a class and as an index type (VAU-BCE-009): the build
        // records a bean whose types are read back as classes, and the extension that made it may run
        // again at boot naming them through the language model.
        for (var type : synBean.getIndexTypes()) {
            types.add(typeName(type));
        }
        var qualifiers = new java.util.TreeSet<String>();
        for (var qualifier : synBean.getQualifiers()) {
            // The instance writes the members left at their default, so that leaving one out and writing its
            // default sign the same bean; a type that cannot be loaded is signed as it is written.
            qualifiers.add(qualifierInstance(qualifier, synBean.getBeanClass().getClassLoader())
                    .map(Object::toString)
                    .orElseGet(() -> io.vidocq.jakartaee.vauban.core.extensions.SyntheticParamCodec
                            .encodeAnnotation(qualifier)));
        }
        var params = new java.util.TreeMap<String, String>();
        // deepToString: an array param would otherwise print its identity, and two identical
        // registrations would no longer collapse
        synBean.getParams().forEach((k, v) -> params.put(k, java.util.Arrays.deepToString(new Object[] {v})));
        return synBean.getBeanClass().getName()
                + "|types=" + types
                + "|qualifiers=" + qualifiers
                + "|scope=" + (synBean.getScopeAnnotation() != null ? synBean.getScopeAnnotation().getName() : "")
                + "|name=" + synBean.getName()
                + "|creator=" + (synBean.getCreatorClass() != null ? synBean.getCreatorClass().getName() : "")
                + "|params=" + params;
    }

    /** An index type written as {@link java.lang.reflect.Type#getTypeName()} writes the same type. */
    static String typeName(io.vidocq.jakartaee.vauban.indexer.model.TypeInfo type) {
        return switch (type) {
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.ClassType(var name) -> name.value();
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.ParameterizedType(var raw, var arguments, _) -> raw.value()
                    + (arguments.isEmpty() ? "" : arguments.stream().map(SyntheticComponentRegistrar::typeName)
                            .collect(java.util.stream.Collectors.joining(", ", "<", ">")));
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.ArrayType(var component, var dimensions) ->
                    typeName(component) + "[]".repeat(dimensions);
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.PrimitiveType(var kind) ->
                    kind.name().toLowerCase(java.util.Locale.ROOT);
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.TypeVariable(var name, _) -> name;
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.WildcardType(var upper, var lower) -> wildcardName(upper, lower);
            case io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.VoidType() -> "void";
        };
    }

    private static String wildcardName(io.vidocq.jakartaee.vauban.indexer.model.TypeInfo upper,
            io.vidocq.jakartaee.vauban.indexer.model.TypeInfo lower) {
        if (lower != null) {
            return "? super " + typeName(lower);
        }
        if (upper != null) {
            return "? extends " + typeName(upper);
        }
        return "?";
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void registerSyntheticBean(
            io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticBeanBuilder<?> synBean,
            List<BeanDescriptor> descriptors,
            Map<DotName, BeanFactory<?>> factories,
            Map<DotName, java.util.function.BiConsumer<Object, CreationalContext<?>>> syntheticDisposers,
            java.util.Set<String> seenSyntheticSignatures) {
        // VAU-BCE-002: the same synthesis logic can run more than once in a single boot
        // (a BCE visible both through the classpath scan and as an explicit bean class,
        // or re-exported as a subclass by an extension wrapper). Registering the same
        // synthetic bean twice makes every matching injection point ambiguous, so
        // identical registrations collapse to the first one.
        if (!seenSyntheticSignatures.add(syntheticSignature(synBean))) {
            return;
        }
        // Descriptor construction is shared with the APT pipeline so the deployment validator
        // sees the same view of synthetic beans at compile time and at runtime.
        var descriptor = io.vidocq.jakartaee.vauban.core.extensions.BceProcessor
                .toBeanDescriptor(synBean, descriptors.size());
        descriptors.add(descriptor);
        var syntheticKey = DotName.of(descriptor.id().value());

        // Create factory using SyntheticBeanCreator
        var creatorParams = synBean.getParams();
        var isDependent = descriptor.scope().equals(io.vidocq.jakartaee.vauban.core.bean.model.ScopeInfo.DEPENDENT);
        factories.put(syntheticKey, syntheticFactory(synBean.getCreatorClass(), creatorParams, isDependent));

        // Register synthetic disposer if present
        var disposerClass = synBean.getDisposerClass();
        if (disposerClass != null) {
            syntheticDisposers.put(syntheticKey, syntheticDisposer(disposerClass, creatorParams));
        }
    }

    /** A factory that creates the synthetic bean through a new instance of its creator class. */
    private static BeanFactory<Object> syntheticFactory(Class<?> creatorClass, Map<String, Object> creatorParams,
                                                        boolean isDependent) {
        return new BeanFactory<>() {
            @Override
            public Object create() { return create((CreationalContext<Object>) null); }
            @Override
            public Object create(CreationalContext<Object> ctx) {
                try {
                    @SuppressWarnings("unchecked")
                    var creator = (jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator<Object>)
                            creatorClass.getDeclaredConstructor().newInstance();
                    var vaubanParams = new io.vidocq.jakartaee.vauban.core.extensions.VaubanParameters(creatorParams);
                    var container = VaubanContainer.current();
                    ScopedValue.CallableOp<Object, Exception> createAction = () -> {
                        var parentCtx = ctx instanceof io.vidocq.jakartaee.vauban.core.context.CreationalContextImpl<?> cci ? cci : null;
                        var lookup = new InstanceImpl<>(container, Object.class, new Annotation[0], null, parentCtx);
                        return creator.create(lookup, vaubanParams);
                    };
                    if (VaubanContainer.getCurrentInjectionPoint() == null && isDependent) {
                        return VaubanContainer.callWithInjectionPoint(VaubanInjectionPoint.EMPTY, createAction);
                    }
                    return createAction.call();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new jakarta.enterprise.inject.CreationException(e);
                }
            }
        };
    }

    /** A disposer that destroys the synthetic bean through a new instance of its disposer class. */
    private static java.util.function.BiConsumer<Object, CreationalContext<?>> syntheticDisposer(
            Class<?> disposerClass, Map<String, Object> creatorParams) {
        return (instance, ctx) -> {
            try {
                @SuppressWarnings("unchecked")
                var disposer = (jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanDisposer<Object>)
                        disposerClass.getDeclaredConstructor().newInstance();
                var vaubanParams = new io.vidocq.jakartaee.vauban.core.extensions.VaubanParameters(creatorParams);
                var container = VaubanContainer.current();
                var lookup = new InstanceImpl<>(container, Object.class, new Annotation[]{jakarta.enterprise.inject.Default.Literal.INSTANCE}, null, (io.vidocq.jakartaee.vauban.core.context.CreationalContextImpl<?>) ctx);
                disposer.dispose(instance, lookup, vaubanParams);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception _) {
                // CDI spec: exceptions in disposer methods are suppressed
            }
        };
    }
}
