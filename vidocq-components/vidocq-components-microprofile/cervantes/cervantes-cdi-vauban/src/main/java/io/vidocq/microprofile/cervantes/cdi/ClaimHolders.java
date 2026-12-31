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
package io.vidocq.microprofile.cervantes.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.build.compatible.spi.BeanInfo;
import jakarta.enterprise.inject.build.compatible.spi.InjectionPointInfo;
import jakarta.enterprise.inject.build.compatible.spi.InterceptorInfo;
import jakarta.enterprise.inject.build.compatible.spi.Messages;
import jakarta.enterprise.inject.build.compatible.spi.ScopeInfo;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.lang.model.declarations.DeclarationInfo;
import jakarta.enterprise.lang.model.declarations.MethodInfo;
import jakarta.enterprise.lang.model.types.ParameterizedType;
import jakarta.enterprise.lang.model.types.Type;
import org.eclipse.microprofile.jwt.Claim;
import org.eclipse.microprofile.jwt.ClaimValue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Which beans hold a {@code @Claim} longer than the request it comes from (BUG-20261205-55), under the rules of
 * MicroProfile JWT 2.1, "Handling of Non-RequestScoped Injection of Claim Values":
 * <ul>
 *   <li>a claim value in a passivation capable bean, {@code @SessionScoped} for example, is refused: "implementations
 *       are required to generate a {@code DeploymentException}". Only a lookup, {@code Instance<T>} or
 *       {@code Provider<T>}, is accepted there;</li>
 *   <li>elsewhere a claim is supported, and "a warning may be issued when the injection point is not a
 *       {@code ClaimValue} or {@code Provider}": such a claim is read once, when the container creates the bean, so
 *       every later caller gets the claim of the first one.</li>
 * </ul>
 *
 * <p>A claim injected by value lives as long as the object that holds it. A {@code @Dependent} bean, or an
 * interceptor, lives as long as the bean it is injected in or intercepts, so both are followed from there. Beans are
 * matched by the names of their types, qualifiers and interceptor bindings, without the values of the members.</p>
 */
final class ClaimHolders {

    private static final String CLAIM = Claim.class.getName();
    private static final String DEFAULT = Default.class.getName();
    private static final String ANY = Any.class.getName();
    private static final String DEPENDENT = Dependent.class.getName();
    private static final String REQUEST_SCOPED = RequestScoped.class.getName();
    /** A REST provider has one instance per application, whatever its scope (Jakarta REST 4.0, section 4.1). */
    private static final String REST_PROVIDER = "jakarta.ws.rs.ext.Provider";
    /**
     * The passivating scopes of the platform, by name: a container may not know the annotations of a scope that comes
     * from an API jar.
     */
    private static final Set<String> PASSIVATING_SCOPES = Set.of(
            "jakarta.enterprise.context.SessionScoped",
            "jakarta.enterprise.context.ConversationScoped",
            "jakarta.transaction.TransactionScoped");
    private static final Set<String> LOOKUPS =
            Set.of("jakarta.inject.Provider", "jakarta.enterprise.inject.Instance");
    private static final Set<String> READ_AT_EACH_CALL = Set.of(ClaimValue.class.getName(), Supplier.class.getName());

    /**
     * A bean or an interceptor, as far as the claims it holds need it.
     *
     * @param name the class that declares it
     * @param lifetime the annotation that makes it outlive the request; {@code null} when it does not, or not by itself
     * @param dependent whether it lives as long as the bean it is injected in
     * @param types the types it is injected as
     * @param qualifiers the names of its qualifiers; for an interceptor, of its bindings
     * @param interceptor whether it is an interceptor
     * @param annotations the names of the annotations of its class and methods, where its interceptor bindings are
     * @param dependencies what it has injected, claims excepted
     * @param claims where it has a claim injected by value
     */
    private record Holder(String name, String lifetime, boolean dependent, Set<String> types, Set<String> qualifiers,
            boolean interceptor, Set<String> annotations, List<Dependency> dependencies, List<String> claims) {

        /** Whether this object is created for {@code owner} and lives as long as it does. */
        boolean livesWith(Holder owner) {
            if (interceptor) {
                return !qualifiers.isEmpty() && owner.annotations.containsAll(qualifiers);
            }
            return dependent && owner.dependencies.stream().anyMatch(this::satisfies);
        }

        private boolean satisfies(Dependency dependency) {
            return types.contains(dependency.type()) && qualifiers.containsAll(dependency.qualifiers());
        }
    }

    /** An injection point that is not a claim: its type, and the names of the qualifiers it asks for. */
    private record Dependency(String type, Set<String> qualifiers) {
    }

    private final List<Holder> holders = new ArrayList<>();

    /** Adds {@code bean}, and reports to {@code messages} the claims it must not have. */
    void add(BeanInfo bean, Messages messages) {
        ClassInfo declaringClass = bean.declaringClass();
        if (declaringClass == null) {
            return; // a built-in bean of the container
        }
        boolean interceptor = bean instanceof InterceptorInfo;
        ScopeInfo scope = interceptor ? null : bean.scope();
        boolean passivating = scope != null && isPassivating(scope);
        List<Dependency> dependencies = new ArrayList<>();
        List<String> claims = new ArrayList<>();
        for (InjectionPointInfo point : bean.injectionPoints()) {
            String wrapper = wrapper(point.type());
            if (LOOKUPS.contains(wrapper)) {
                continue; // what it gives is created at each call
            }
            Set<String> qualifiers = names(point.qualifiers());
            if (!qualifiers.contains(CLAIM)) {
                dependencies.add(new Dependency(point.type().toString(), asked(qualifiers)));
            } else if (passivating) {
                messages.error(refusal(site(point.declaration()), scope, declaringClass), point.declaration());
            } else if (!READ_AT_EACH_CALL.contains(wrapper)) {
                claims.add(site(point.declaration()));
            }
        }
        Set<String> annotations = annotations(declaringClass);
        holders.add(new Holder(declaringClass.name(), lifetime(scope, annotations),
                scope != null && DEPENDENT.equals(scope.name()),
                bean.types().stream().map(Type::toString).collect(Collectors.toSet()),
                interceptor ? names(((InterceptorInfo) bean).interceptorBindings()) : withDefault(bean.qualifiers()),
                interceptor, annotations, dependencies, claims));
    }

    /**
     * Where a claim is kept longer than the request it comes from, as {@code site, held by the @Scope bean Class}; the
     * beans {@link #add} refused excepted.
     */
    List<String> keptClaims() {
        if (holders.stream().allMatch(holder -> holder.claims().isEmpty())) {
            return List.of();
        }
        Set<String> kept = new LinkedHashSet<>();
        for (Holder holder : holders) {
            if (holder.lifetime() != null) {
                collect(holder, holder, new HashSet<>(), kept);
            }
        }
        return List.copyOf(kept);
    }

    private void collect(Holder owner, Holder current, Set<Holder> visited, Set<String> kept) {
        if (!visited.add(current)) {
            return;
        }
        for (String claim : current.claims()) {
            kept.add(claim + ", held by the @" + simpleName(owner.lifetime()) + " bean " + owner.name());
        }
        for (Holder holder : holders) {
            if (holder.livesWith(current)) {
                collect(owner, holder, visited, kept);
            }
        }
    }

    /** The annotation that makes a bean of {@code scope} outlive the request, or {@code null}. */
    private static String lifetime(ScopeInfo scope, Set<String> annotations) {
        if (scope == null || REQUEST_SCOPED.equals(scope.name())) {
            return null;
        }
        if (annotations.contains(REST_PROVIDER)) {
            return REST_PROVIDER;
        }
        return DEPENDENT.equals(scope.name()) ? null : scope.name();
    }

    private static boolean isPassivating(ScopeInfo scope) {
        if (PASSIVATING_SCOPES.contains(scope.name())) {
            return true;
        }
        AnnotationInfo normal = scope.annotation().annotation(NormalScope.class);
        return normal != null && normal.hasMember("passivating") && normal.member("passivating").asBoolean();
    }

    private static String refusal(String site, ScopeInfo scope, ClassInfo bean) {
        return "@Claim at " + site + ": a claim value cannot be injected in a bean of a passivating scope, and "
                + bean.name() + " is @" + simpleName(scope.name()) + ". Inject an Instance<T> or a Provider<T> and ask it"
                + " for the claim at each call, or inject the JsonWebToken (MicroProfile JWT, \"Handling of"
                + " Non-RequestScoped Injection of Claim Values\")";
    }

    /** The generic class of a parameterized type, the type itself otherwise. */
    private static String wrapper(Type type) {
        return type instanceof ParameterizedType parameterized
                ? parameterized.genericClass().declaration().name() : type.toString();
    }

    private static Set<String> names(Collection<AnnotationInfo> annotations) {
        return annotations.stream().map(AnnotationInfo::name).collect(Collectors.toSet());
    }

    /** What an injection point asks for: {@code @Default} for no qualifier, and nothing for {@code @Any}. */
    private static Set<String> asked(Set<String> qualifiers) {
        if (qualifiers.isEmpty()) {
            return Set.of(DEFAULT);
        }
        return qualifiers.stream().filter(name -> !ANY.equals(name)).collect(Collectors.toSet());
    }

    /** The qualifiers of a bean, and {@code @Default} when it has no other than {@code @Any} and {@code @Named}. */
    private static Set<String> withDefault(Collection<AnnotationInfo> qualifiers) {
        Set<String> names = names(qualifiers);
        if (Set.of(ANY, "jakarta.inject.Named").containsAll(names)) {
            names.add(DEFAULT);
        }
        return names;
    }

    private static Set<String> annotations(ClassInfo declaringClass) {
        Set<String> names = names(declaringClass.annotations());
        for (MethodInfo method : declaringClass.methods()) {
            names.addAll(names(method.annotations()));
        }
        return names;
    }

    /** {@code Class#field}, or {@code Class#method(parameter)}. */
    static String site(DeclarationInfo declaration) {
        return switch (declaration.kind()) {
            case FIELD -> declaration.asField().declaringClass().name() + "#" + declaration.asField().name();
            case PARAMETER -> {
                MethodInfo method = declaration.asParameter().declaringMethod();
                yield method.declaringClass().name() + "#" + (method.isConstructor() ? "<init>" : method.name())
                        + "(" + declaration.asParameter().name() + ")";
            }
            default -> String.valueOf(declaration);
        };
    }

    private static String simpleName(String className) {
        return className.substring(Math.max(className.lastIndexOf('.'), className.lastIndexOf('$')) + 1);
    }
}
