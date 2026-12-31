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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.QualifierInstance;
import io.vidocq.jakartaee.vauban.core.container.BuiltInBean;
import io.vidocq.jakartaee.vauban.core.container.CodegenCoverage;
import io.vidocq.jakartaee.vauban.core.container.ManagedBean;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.inject.Named;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * What Vauban's metadata says of the application's beans, interceptors and observers, read once at boot, as strings
 * only: no {@link Class}, no {@link Bean}, nothing of the application is kept, so that the inventory outlives nothing.
 *
 * <p>The tables hold at most {@value #MAX_ROWS} rows, the console's limit, the application's first; each total says
 * how many rows were left out.
 *
 * @param scopes           the enabled beans by scope, most first, such as {@code application-scoped → 18}
 * @param beans            the enabled beans, all of them
 * @param applicationBeans those of the application
 * @param beanRows         the rows of the beans table
 * @param interceptors     the interceptors, all of them
 * @param applicationInterceptors those of the application
 * @param interceptorRows  the rows of the interceptors table
 * @param observers        the observer methods, all of them
 * @param applicationObservers those of the application
 * @param observerRows     the rows of the observers table
 * @param applicationRule  how the application's classes were told apart from the libraries'
 * @param beanCodegen      how many beans each code-generation verdict has, such as {@code 41 APT, 3 partial}
 * @param interceptorCodegen the same for the interceptors
 * @param observerCodegen  the same for the observers
 */
record CdiInventory(Map<String, Integer> scopes, int beans, int applicationBeans, List<List<String>> beanRows,
                    int interceptors, int applicationInterceptors, List<List<String>> interceptorRows,
                    int observers, int applicationObservers, List<List<String>> observerRows,
                    String applicationRule, String beanCodegen, String interceptorCodegen, String observerCodegen) {

    /** The rows of a table the console keeps. */
    static final int MAX_ROWS = 100;
    private static final String CODEGEN = "codegen";
    private static final String BY_REFLECTION = "by reflection";
    private static final String SCOPED = "Scoped";
    static final List<String> BEAN_COLUMNS = List.of("class", "kind", "scope", "qualifiers", "alternative", "from",
            CODEGEN, BY_REFLECTION);
    static final List<String> INTERCEPTOR_COLUMNS = List.of("interceptor", "bindings", "priority", "from", CODEGEN,
            BY_REFLECTION);
    static final List<String> OBSERVER_COLUMNS = List.of("event", "qualifiers", "observer", "mode", "from",
            CODEGEN, BY_REFLECTION);
    private static final int BEAN_FROM = BEAN_COLUMNS.indexOf("from");
    private static final int INTERCEPTOR_FROM = INTERCEPTOR_COLUMNS.indexOf("from");
    private static final int OBSERVER_FROM = OBSERVER_COLUMNS.indexOf("from");

    private static final String APPLICATION = "application";
    private static final String LIBRARY = "library";
    /** The packages of the runtime when the application has no layer of its own. */
    private static final List<String> RUNTIME_PACKAGES = List.of("io.vidocq.", "jakarta.", "java.");

    CdiInventory {
        scopes = Collections.unmodifiableMap(new LinkedHashMap<>(scopes));
        beanRows = List.copyOf(beanRows);
        interceptorRows = List.copyOf(interceptorRows);
        observerRows = List.copyOf(observerRows);
    }

    /**
     * How the classes of the application are told apart from the libraries'.
     *
     * @param rule          what the boot facts say of it
     * @param isApplication whether a class, by its binary name, is the application's; holds strings only
     */
    record ApplicationClasses(String rule, Predicate<String> isApplication) {

        ApplicationClasses {
            Objects.requireNonNull(rule, "rule");
            Objects.requireNonNull(isApplication, "isApplication");
        }

        /**
         * The classes of the application's module layer, when Vidocq booted it in one; otherwise, in a flat launch,
         * every class outside the {@code io.vidocq}, {@code jakarta} and {@code java} packages, and those of the
         * main module, whatever their package.
         *
         * @param layer      the application's layer, {@link io.vidocq.runtime.spi.ApplicationLayer#current()}
         * @param mainModule the module the JVM was launched with, {@code jdk.module.main}, or {@code null}
         */
        static ApplicationClasses of(Optional<ModuleLayer> layer, String mainModule) {
            if (layer.isPresent()) {
                Set<String> packages = packages(layer.get().modules());
                return new ApplicationClasses("the classes of the application's module layer",
                        name -> packages.contains(packageOf(name)));
            }
            Set<String> main = mainModule == null ? Set.of()
                    : ModuleLayer.boot().findModule(mainModule).map(module -> packages(Set.of(module)))
                            .orElse(Set.of());
            return new ApplicationClasses("the classes outside the io.vidocq, jakarta and java packages, and those "
                    + "of the main module: this launch has no application layer",
                    name -> main.contains(packageOf(name))
                            || RUNTIME_PACKAGES.stream().noneMatch(name::startsWith));
        }

        private static Set<String> packages(Set<Module> modules) {
            Set<String> packages = new HashSet<>();
            modules.forEach(module -> packages.addAll(module.getPackages()));
            return Set.copyOf(packages);
        }
    }

    /**
     * How Vauban covers each row with generated code, as three functions so a test can hand rows of its own. Read
     * once with the inventory; only strings are kept.
     *
     * @param beans        the coverage of a bean
     * @param interceptors the coverage of an interceptor
     * @param observers    the coverage of an observer method
     */
    record Coverages(Function<Bean<?>, CodegenCoverage.Coverage> beans,
                     Function<InterceptorDescriptor, CodegenCoverage.Coverage> interceptors,
                     Function<ObserverDescriptor, CodegenCoverage.Coverage> observers) {

        private static final CodegenCoverage.Coverage NOT_EVALUATED =
                new CodegenCoverage.Coverage(CodegenCoverage.Verdict.NOT_APPLICABLE, List.of());

        /** Every row {@code n/a}. */
        static final Coverages NONE = new Coverages(bean -> NOT_EVALUATED, interceptor -> NOT_EVALUATED,
                observer -> NOT_EVALUATED);

        /** What {@code coverage} says of each row. */
        static Coverages of(CodegenCoverage coverage) {
            return new Coverages(coverage::of, coverage::of, coverage::of);
        }
    }

    /**
     * Reads the metadata of {@code container}: the enabled beans its bean manager knows, of any type and qualifier,
     * its interceptors and its observer methods, and how Vauban covers each with generated code. Creates no bean and
     * reads no context.
     *
     * @param container   the running container
     * @param application how to tell the application's classes apart
     */
    static CdiInventory read(VaubanContainer container, ApplicationClasses application) {
        return of(container.getBeanManager().getBeans(Object.class, Any.Literal.INSTANCE),
                container.interceptorManager().getInterceptors(), container.eventDispatcher().observers(),
                application, Coverages.of(container.codegenCoverage()));
    }

    /**
     * The inventory of these beans, interceptors and observers, every row {@code n/a} for code generation.
     *
     * @param beans        the enabled beans
     * @param interceptors the interceptors
     * @param observers    the observer methods
     * @param application  how to tell the application's classes apart
     */
    static CdiInventory of(Collection<? extends Bean<?>> beans, List<InterceptorDescriptor> interceptors,
                           List<ObserverDescriptor> observers, ApplicationClasses application) {
        return of(beans, interceptors, observers, application, Coverages.NONE);
    }

    /**
     * The inventory of these beans, interceptors and observers.
     *
     * @param beans        the enabled beans
     * @param interceptors the interceptors
     * @param observers    the observer methods
     * @param application  how to tell the application's classes apart
     * @param coverages    how Vauban covers each row with generated code
     */
    static CdiInventory of(Collection<? extends Bean<?>> beans, List<InterceptorDescriptor> interceptors,
                           List<ObserverDescriptor> observers, ApplicationClasses application, Coverages coverages) {
        Predicate<String> ofApplication = application.isApplication();
        Map<String, Integer> scopes = new TreeMap<>();
        List<List<String>> beanRows = new ArrayList<>();
        List<CodegenCoverage.Coverage> beanCoverages = new ArrayList<>();
        for (Bean<?> bean : beans) {
            String scope = scope(bean.getScope());
            scopes.merge(scope, 1, Integer::sum);
            String name = bean.getBeanClass().getName();
            CodegenCoverage.Coverage coverage = coverages.beans().apply(bean);
            beanCoverages.add(coverage);
            beanRows.add(List.of(name, kind(bean), scope, qualifiers(bean.getQualifiers()),
                    bean.isAlternative() ? "yes" : "no", from(ofApplication, name), codegen(coverage),
                    byReflection(coverage)));
        }
        List<List<String>> interceptorRows = new ArrayList<>();
        List<CodegenCoverage.Coverage> interceptorCoverages = new ArrayList<>();
        for (InterceptorDescriptor interceptor : interceptors) {
            String name = interceptor.interceptorClass().value();
            CodegenCoverage.Coverage coverage = coverages.interceptors().apply(interceptor);
            interceptorCoverages.add(coverage);
            interceptorRows.add(List.of(name, annotations(interceptor.bindings()),
                    interceptor.enabled() ? String.valueOf(interceptor.priority()) : "disabled: no @Priority",
                    from(ofApplication, name), codegen(coverage), byReflection(coverage)));
        }
        List<List<String>> observerRows = new ArrayList<>();
        List<CodegenCoverage.Coverage> observerCoverages = new ArrayList<>();
        for (ObserverDescriptor observer : observers) {
            String name = observer.declaringClass().value();
            List<DotName> qualifiers = observer.qualifiers().stream().map(QualifierInstance::annotationName)
                    .filter(qualifier -> !qualifier.equals(QualifierInstance.ANY_NAME)).toList();
            CodegenCoverage.Coverage coverage = coverages.observers().apply(observer);
            observerCoverages.add(coverage);
            observerRows.add(List.of(type(observer.eventType()), annotations(qualifiers),
                    name + "#" + observer.methodName(), observer.async() ? "async" : "sync",
                    from(ofApplication, name), codegen(coverage), byReflection(coverage)));
        }
        Map<String, Integer> byCount = new LinkedHashMap<>();
        scopes.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(entry -> byCount.put(entry.getKey(), entry.getValue()));
        return new CdiInventory(byCount, beanRows.size(), ofApplication(beanRows, BEAN_FROM),
                firstRows(beanRows, BEAN_FROM),
                interceptorRows.size(), ofApplication(interceptorRows, INTERCEPTOR_FROM),
                firstRows(interceptorRows, INTERCEPTOR_FROM),
                observerRows.size(), ofApplication(observerRows, OBSERVER_FROM),
                firstRows(observerRows, OBSERVER_FROM),
                application.rule(), codegenSummary(beanCoverages), codegenSummary(interceptorCoverages),
                codegenSummary(observerCoverages));
    }

    /**
     * A scope as the boot facts name it: {@code application-scoped} for {@code ApplicationScoped},
     * {@code dependent}, {@code singleton}.
     *
     * @param scope the scope annotation, {@code null} for {@code @Dependent}
     */
    static String scope(Class<? extends Annotation> scope) {
        if (scope == null || scope == Dependent.class) {
            return "dependent";
        }
        String name = scope.getSimpleName();
        if (name.endsWith(SCOPED) && name.length() > SCOPED.length()) {
            return name.substring(0, name.length() - SCOPED.length()).toLowerCase(Locale.ROOT) + "-scoped";
        }
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * A type with the simple names of its classes, such as {@code List<Order>} or {@code int[]}.
     *
     * @param type the type, as Vauban's index keeps it
     */
    static String type(TypeInfo type) {
        return switch (type) {
            case TypeInfo.ClassType(var name) -> name.simpleName();
            case TypeInfo.ParameterizedType(var rawType, var typeArguments, _) when typeArguments.isEmpty() ->
                    rawType.simpleName();
            case TypeInfo.ParameterizedType(var rawType, var typeArguments, _) -> rawType.simpleName()
                    + typeArguments.stream().map(CdiInventory::type)
                            .collect(Collectors.joining(", ", "<", ">"));
            case TypeInfo.ArrayType(var componentType, var dimensions) -> type(componentType) + "[]".repeat(dimensions);
            case TypeInfo.PrimitiveType(var kind) -> kind.name().toLowerCase(Locale.ROOT);
            case TypeInfo.TypeVariable variable -> variable.name();
            case TypeInfo.WildcardType(var upperBound, var lowerBound) -> wildcard(upperBound, lowerBound);
            case TypeInfo.VoidType _ -> "void";
        };
    }

    /** A wildcard: {@code ? super} its lower bound, else {@code ? extends} its upper bound, or {@code ?} alone. */
    private static String wildcard(TypeInfo upperBound, TypeInfo lowerBound) {
        if (lowerBound != null) {
            return "? super " + type(lowerBound);
        }
        return upperBound == null || isObject(upperBound) ? "?" : "? extends " + type(upperBound);
    }

    private static boolean isObject(TypeInfo type) {
        return type instanceof TypeInfo.ClassType(var name) && "java.lang.Object".equals(name.value());
    }

    /** Where a bean comes from, as Vauban made it. */
    private static String kind(Bean<?> bean) {
        if (bean instanceof ManagedBean<?> managed) {
            BeanDescriptor.BeanKind kind = managed.descriptor().kind();
            return kind == null ? "managed" : kind.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        }
        return bean instanceof BuiltInBean<?> ? "built-in" : "other";
    }

    /** The qualifiers of a bean, {@code @Any} left out since every bean has it. */
    private static String qualifiers(Set<Annotation> qualifiers) {
        return qualifiers.stream().filter(qualifier -> !(qualifier instanceof Any)).map(CdiInventory::annotation)
                .sorted().collect(Collectors.joining(", "));
    }

    /** {@code @Named("clock")}, {@code @Default}: the simple name, and the members when there are some. */
    private static String annotation(Annotation annotation) {
        Class<? extends Annotation> type = annotation.annotationType();
        if (annotation instanceof Named named) {
            return "@Named(\"" + named.value() + "\")";
        }
        String text = annotation.toString();
        String prefix = "@" + type.getName();
        String members = text.startsWith(prefix) ? text.substring(prefix.length()) : "";
        return "@" + type.getSimpleName() + ("()".equals(members) ? "" : members);
    }

    private static String annotations(Collection<DotName> names) {
        return names.stream().map(name -> "@" + name.simpleName()).sorted().collect(Collectors.joining(", "));
    }

    private static String from(Predicate<String> ofApplication, String className) {
        return ofApplication.test(className) ? APPLICATION : LIBRARY;
    }

    /** A verdict as the console writes it: {@code APT}, {@code Class-File}, {@code partial}, {@code n/a}… */
    static String codegen(CodegenCoverage.Coverage coverage) {
        return label(coverage.verdict());
    }

    private static String label(CodegenCoverage.Verdict verdict) {
        return switch (verdict) {
            case APT -> "APT";
            case CLASS_FILE -> "Class-File";
            case APT_AND_CLASS_FILE -> "APT + Class-File";
            case PARTIAL -> "partial";
            case REFLECTION -> "reflection";
            case UNKNOWN -> "unknown";
            case NOT_APPLICABLE -> "n/a";
            // A verdict a newer Vauban adds (a bean its builder creates by a registered factory, for instance) reads
            // as its name until the console names it: the console keeps compiling against either Vauban.
            default -> verdict.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        };
    }

    /** The operations that fall back, or that a provider predating coverage leaves unknown; empty when none. */
    static String byReflection(CodegenCoverage.Coverage coverage) {
        String operations = String.join(", ", coverage.byReflection());
        return coverage.verdict() == CodegenCoverage.Verdict.UNKNOWN
                ? "provider predates coverage: " + operations : operations;
    }

    /** {@code 41 APT, 3 partial, 20 reflection}: each verdict met, in the order of the verdicts; empty when none. */
    private static String codegenSummary(List<CodegenCoverage.Coverage> coverages) {
        Map<CodegenCoverage.Verdict, Integer> counts = new EnumMap<>(CodegenCoverage.Verdict.class);
        coverages.forEach(coverage -> counts.merge(coverage.verdict(), 1, Integer::sum));
        return counts.entrySet().stream().map(entry -> entry.getValue() + " " + label(entry.getKey()))
                .collect(Collectors.joining(", "));
    }

    private static int ofApplication(List<List<String>> rows, int from) {
        return (int) rows.stream().filter(row -> APPLICATION.equals(row.get(from))).count();
    }

    /** The application's rows first, then by their first cell; the first {@value #MAX_ROWS}. */
    private static List<List<String>> firstRows(List<List<String>> rows, int from) {
        Comparator<List<String>> applicationFirst = Comparator
                .comparing((List<String> row) -> !APPLICATION.equals(row.get(from)))
                .thenComparing(row -> row.getFirst());
        return rows.stream().sorted(applicationFirst).limit(MAX_ROWS).toList();
    }

    private static String packageOf(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? "" : className.substring(0, dot);
    }
}
