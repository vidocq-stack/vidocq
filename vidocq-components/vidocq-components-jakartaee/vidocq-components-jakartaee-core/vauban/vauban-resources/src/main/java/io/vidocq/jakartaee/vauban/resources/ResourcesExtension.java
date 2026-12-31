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
package io.vidocq.jakartaee.vauban.resources;

import io.vidocq.jakartaee.vauban.naming.JndiBindings;
import io.vidocq.jakartaee.vauban.naming.JndiNameProvider;
import jakarta.annotation.Resource;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.build.compatible.spi.BeanInfo;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.FieldConfig;
import jakarta.enterprise.inject.build.compatible.spi.InjectionPointInfo;
import jakarta.enterprise.inject.build.compatible.spi.Messages;
import jakarta.enterprise.inject.build.compatible.spi.MethodConfig;
import jakarta.enterprise.inject.build.compatible.spi.Registration;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationMember;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.lang.model.declarations.DeclarationInfo;
import jakarta.enterprise.lang.model.declarations.MethodInfo;
import jakarta.enterprise.lang.model.types.ClassType;
import jakarta.enterprise.lang.model.types.Type;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Injects the {@code @Resource} sites of the deployment, as an application server does.
 *
 * <p>{@code @Enhancement} turns every non-static {@code @Resource} field into an {@code @Inject} field, and every
 * {@code @Resource} setter into an initializer, each qualified by {@link ResourceName} with the {@code java:} name
 * the annotation denotes ({@link ResourceNames}). {@code @Registration} collects, from the beans themselves, the
 * injection points that qualifier marks — so a {@code @Resource} site of a class that is no bean injects nothing
 * and checks nothing — and the class-level references. {@code @Synthesis} registers one synthetic bean per
 * required type, whose creator looks the name of the current injection point up in the running naming service,
 * the links of the class-level references, the provider that answers the derived name of a site that gives none
 * with the platform default resource of its type ({@link ResourcePlatformDefaults}) when nothing binds it, and a
 * {@link Startup} check that fails the start on every name nothing binds.
 *
 * <p>The extension reads no configuration: the names come from the annotations of the deployment's classes only,
 * and what the start must check travels as plain text in the parameters of the synthetic beans and of the
 * observer, which a container that freezes its extensions keeps with them.
 */
public final class ResourcesExtension implements BuildCompatibleExtension {

    /** The members of {@code @Resource} this extension reads. */
    private static final String NAME = "name";

    private static final String LOOKUP = "lookup";

    private static final String MAPPED_NAME = "mappedName";

    private static final String TYPE = "type";

    /** The injection points the enhancement created, keyed by name and site. */
    private final Map<String, Ref> injections = new LinkedHashMap<>();

    /** The class-level references, keyed by reference name. */
    private final Map<String, ClassRef> references = new LinkedHashMap<>();

    /** The types a synthetic bean must answer, deduplicated by their text. */
    private final Map<String, Type> types = new LinkedHashMap<>();

    /** The derived name of each site that gives none, and the platform default name of its type. */
    private final Map<String, String> platformDefaults = new LinkedHashMap<>();

    /** An injection point to satisfy and to check at start. */
    private record Ref(String name, String site, String type) {
    }

    /** A class-level reference, and the target it links to when it declares one. */
    private record ClassRef(String name, String target, String site, String type) {
    }

    @Enhancement(types = Object.class, withSubtypes = true)
    public void resourceField(FieldConfig field, Messages messages) {
        var resources = field.info().repeatableAnnotation(Resource.class);
        if (resources.isEmpty() || field.info().isStatic()) {
            // a static field is no injection site: the container leaves it alone
            return;
        }
        if (resources.size() > 1) {
            messages.error("Several @Resource on the same field: one resource per injection site", field.info());
            return;
        }
        var resource = resources.iterator().next();
        String name = ResourceNames.injectionName(
                stringMember(resource, NAME), stringMember(resource, LOOKUP), stringMember(resource, MAPPED_NAME),
                field.info().declaringClass().name(), field.info().name());
        field.addAnnotation(Inject.class);
        field.addAnnotation(new ResourceNameLiteral(name));
    }

    @Enhancement(types = Object.class, withSubtypes = true)
    public void resourceMethod(MethodConfig method, Messages messages) {
        var resources = method.info().repeatableAnnotation(Resource.class);
        if (resources.isEmpty() || method.info().isStatic()) {
            return;
        }
        if (resources.size() > 1) {
            messages.error("Several @Resource on the same method: one resource per injection site", method.info());
            return;
        }
        var parameters = method.parameters();
        if (parameters.size() != 1) {
            messages.error("@Resource on a method marks a setter: exactly one parameter is expected", method.info());
            return;
        }
        var resource = resources.iterator().next();
        String name = ResourceNames.injectionName(
                stringMember(resource, NAME), stringMember(resource, LOOKUP), stringMember(resource, MAPPED_NAME),
                method.info().declaringClass().name(),
                ResourceNames.propertyName(method.info().name()));
        method.addAnnotation(Inject.class);
        parameters.getFirst().addAnnotation(new ResourceNameLiteral(name));
    }

    @Registration(types = Object.class)
    public void collectResources(BeanInfo bean, Messages messages) {
        ClassInfo declaring = bean.declaringClass();
        if (declaring != null) {
            for (var resource : declaring.repeatableAnnotation(Resource.class)) {
                String name = ResourceNames.referenceName(stringMember(resource, NAME), declaring.name());
                String target = ResourceNames.linkTarget(
                        stringMember(resource, LOOKUP), stringMember(resource, MAPPED_NAME));
                var previous = references.putIfAbsent(name,
                        new ClassRef(name, target, declaring.name(), typeMember(resource)));
                if (previous != null && !previous.target().equals(target)) {
                    messages.error("Two class-level @Resource declare " + name + " with different targets", declaring);
                }
            }
        }
        for (InjectionPointInfo injectionPoint : bean.injectionPoints()) {
            String name = resourceName(injectionPoint);
            if (name == null) {
                continue;
            }
            Type type = injectionPoint.type();
            types.putIfAbsent(type.toString(), type);
            String site = site(injectionPoint.declaration());
            injections.putIfAbsent(name + "@" + site, new Ref(name, site, typeOf(injectionPoint.declaration())));
            collectPlatformDefault(name, injectionPoint);
        }
    }

    /** The platform default of a site that gives no name: of the type it declares, else of the type it injects. */
    private void collectPlatformDefault(String name, InjectionPointInfo injectionPoint) {
        AnnotationInfo resource = resourceOf(injectionPoint.declaration());
        if (resource == null || !stringMember(resource, NAME).isEmpty() || !stringMember(resource, LOOKUP).isEmpty()
                || !stringMember(resource, MAPPED_NAME).isEmpty()) {
            return;
        }
        String declared = typeMember(resource);
        String type = declared.isEmpty() || declared.equals(Object.class.getName())
                ? className(injectionPoint.type()) : declared;
        String platformDefault = ResourcePlatformDefaults.nameOf(type);
        if (!platformDefault.isEmpty()) {
            platformDefaults.putIfAbsent(name, platformDefault);
        }
    }

    @Synthesis
    public void synthesize(SyntheticComponents components) {
        for (Type type : types.values()) {
            components.addBean(Object.class)
                    .type(type)
                    .qualifier(ResourceName.class)
                    .scope(Dependent.class)
                    .createWith(ResourceSyntheticCreator.class);
        }
        registerReferences(components);
        registerPlatformDefaults(components);
        registerStartCheck(components);
    }

    /** The class-level references that name a target, bound as links of the component environment. */
    private void registerReferences(SyntheticComponents components) {
        List<ClassRef> linked = references.values().stream().filter(ref -> !ref.target().isEmpty()).toList();
        if (linked.isEmpty()) {
            return;
        }
        components.addBean(JndiBindings.class)
                .type(JndiBindings.class)
                .scope(Dependent.class)
                .createWith(ResourceReferencesCreator.class)
                .withParam(ResourceReferencesCreator.NAMES, linked.stream().map(ClassRef::name).toArray(String[]::new))
                .withParam(ResourceReferencesCreator.TARGETS,
                        linked.stream().map(ClassRef::target).toArray(String[]::new));
    }

    /** The provider that answers the derived names nothing binds with the platform defaults. */
    private void registerPlatformDefaults(SyntheticComponents components) {
        if (platformDefaults.isEmpty()) {
            return;
        }
        // @Singleton: one instance for every lookup, and no client proxy to generate
        components.addBean(JndiNameProvider.class)
                .type(JndiNameProvider.class)
                .scope(Singleton.class)
                .createWith(ResourceDefaultsCreator.class)
                .withParam(ResourceDefaultsCreator.NAMES, platformDefaults.keySet().toArray(String[]::new))
                .withParam(ResourceDefaultsCreator.DEFAULTS, platformDefaults.values().toArray(String[]::new));
    }

    /** The check that every name the deployment denotes is bound, run when the application starts. */
    private void registerStartCheck(SyntheticComponents components) {
        List<Ref> all = new ArrayList<>(injections.values());
        for (ClassRef reference : references.values()) {
            all.add(new Ref(reference.name(), reference.site(), reference.type()));
        }
        if (all.isEmpty()) {
            return;
        }
        components.addObserver(Startup.class)
                .priority(ResourceStartCheck.PRIORITY)
                .withParam(ResourceStartCheck.NAMES, all.stream().map(Ref::name).toArray(String[]::new))
                .withParam(ResourceStartCheck.SITES, all.stream().map(Ref::site).toArray(String[]::new))
                .withParam(ResourceStartCheck.TYPES, all.stream().map(Ref::type).toArray(String[]::new))
                .observeWith(ResourceStartCheck.class);
    }

    /** The name a {@link ResourceName} qualifier carries, or {@code null} when the point has none. */
    private static String resourceName(InjectionPointInfo injectionPoint) {
        for (AnnotationInfo qualifier : injectionPoint.qualifiers()) {
            if (qualifier.name().equals(ResourceName.class.getName())) {
                AnnotationMember value = qualifier.member("value");
                return value != null && value.isString() ? value.asString() : "";
            }
        }
        return null;
    }

    /** The {@code type()} member of the {@code @Resource} the site declares, as a binary name, or empty. */
    private static String typeOf(DeclarationInfo declaration) {
        AnnotationInfo resource = resourceOf(declaration);
        return resource == null ? "" : typeMember(resource);
    }

    /** The {@code @Resource} a field or a setter parameter denotes: on the field, on the method for a parameter. */
    private static AnnotationInfo resourceOf(DeclarationInfo declaration) {
        if (declaration == null) {
            return null;
        }
        return switch (declaration.kind()) {
            case FIELD -> firstResource(declaration);
            case PARAMETER -> firstResource(declaration.asParameter().declaringMethod());
            default -> null;
        };
    }

    private static AnnotationInfo firstResource(DeclarationInfo declaration) {
        var resources = declaration.repeatableAnnotation(Resource.class);
        return resources.isEmpty() ? null : resources.iterator().next();
    }

    /** The {@code type()} member of a {@code @Resource}, as a binary class name, or empty when absent. */
    private static String typeMember(AnnotationInfo resource) {
        AnnotationMember type = resource.member(TYPE);
        if (type == null || !type.isClass()) {
            return "";
        }
        return className(type.asType());
    }

    /** The binary name of a class type, or empty for any other type. */
    private static String className(Type type) {
        return type instanceof ClassType classType ? classType.declaration().name() : "";
    }

    private static String stringMember(AnnotationInfo annotation, String member) {
        AnnotationMember value = annotation.member(member);
        return value != null && value.isString() ? value.asString() : "";
    }

    /** Where the value is injected: {@code Class#field}, or {@code Class#method(parameter)}. */
    private static String site(DeclarationInfo declaration) {
        if (declaration == null) {
            return "?";
        }
        return switch (declaration.kind()) {
            case FIELD -> {
                var field = declaration.asField();
                yield field.declaringClass().name() + "#" + field.name();
            }
            case PARAMETER -> {
                var parameter = declaration.asParameter();
                MethodInfo method = parameter.declaringMethod();
                yield method.declaringClass().name() + "#" + (method.isConstructor() ? "<init>" : method.name())
                        + "(" + parameter.name() + ")";
            }
            default -> String.valueOf(declaration);
        };
    }
}
