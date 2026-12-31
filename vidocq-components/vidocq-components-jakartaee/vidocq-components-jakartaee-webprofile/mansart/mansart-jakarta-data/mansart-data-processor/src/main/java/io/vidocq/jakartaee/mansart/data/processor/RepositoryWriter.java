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
package io.vidocq.jakartaee.mansart.data.processor;

import io.vidocq.jakartaee.mansart.data.core.QueryMethodParser;
import io.vidocq.jakartaee.mansart.data.core.RepositoryInvoker;

import javax.annotation.processing.Messager;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

/**
 * Generates {@code XxxRepositoryImpl} for an interface annotated with {@code @jakarta.data.repository.Repository}.
 *
 * <p>M3a scope: implements only the methods inherited from {@code BasicRepository<T, K>} or
 * {@code CrudRepository<T, K>} (save, findById, findAll, deleteById, delete, count, existsById).
 * Custom abstract methods raise an {@code UnsupportedOperationException} until M3b adds derived
 * query methods and {@code @Query} JDQL.
 */
final class RepositoryWriter {

    private static final String BASIC_REPOSITORY = "jakarta.data.repository.BasicRepository";
    private static final String CRUD_REPOSITORY  = "jakarta.data.repository.CrudRepository";
    private static final String DATA_REPOSITORY  = "jakarta.data.repository.DataRepository";
    private static final String OPTIONAL   = "java.util.Optional";
    private static final String STREAM     = "java.util.stream.Stream";
    private static final String LIST       = "java.util.List";
    private static final String COLLECTION = "java.util.Collection";
    private static final String ITERABLE   = "java.lang.Iterable";
    private static final String VALUE      = "value";
    private static final String RETURN     = "return ";
    private static final String MODEL_CAST = ".$MODEL, (";
    private static final String TRANSACTIONAL = "jakarta.transaction.Transactional";
    private static final String ADD_PART = "_parts.add(";
    private static final String ADD_ARG = "_args.add(";
    private static final String IS_NULL_OPEN = ".IsNull(";
    private static final String IS_NOT_NULL_OPEN = ".IsNotNull(";
    private static final String LIKE_OPEN = ".Like(";
    private static final String WHERE_TYPE = "io.vidocq.jakartaee.mansart.data.dialect.Where";
    private static final String RETURN_QUERY_ONE = "return runtime.queryOne(";
    private static final String MODEL_WHERE_ARGS = ".$MODEL, _w, _xs);";
    private static final String MODEL_ARG = ".$MODEL, ";
    private static final String INVOKER = RepositoryInvoker.class.getName();
    private static final String END_METHOD = "    }";

    private final SourceSink sink;
    private final Elements elements;
    private final Types    types;
    private final EntityRegistry entityRegistry;
    private final Messager messager; // nullable — null in the Maven-plugin path
    /** How a method no query derives from is reported: an error unless the processor option says warn. */
    private final Diagnostic.Kind unresolvedMethods;
    /** The entity of the repository {@link #emit} is writing; APT runs single-threaded. */
    private TypeElement emittedEntity;

    RepositoryWriter(SourceSink sink, Elements elements, Types types, EntityRegistry entityRegistry,
                     Messager messager) {
        this(sink, elements, types, entityRegistry, messager, Diagnostic.Kind.ERROR);
    }

    RepositoryWriter(SourceSink sink, Elements elements, Types types, EntityRegistry entityRegistry,
                     Messager messager, Diagnostic.Kind unresolvedMethods) {
        this.sink = sink;
        this.unresolvedMethods = unresolvedMethods;
        this.elements = elements;
        this.types = types;
        this.entityRegistry = entityRegistry;
        this.messager = messager;
    }

    /**
     * M8-3i — builds a {@link QueryMethodParser.PathResolver} backed by the cross-entity
     * {@link EntityRegistry}. Given a CamelCase chunk, tries the longest-prefix match against
     * the current entity's attributes; if that prefix is a relation, recurses into the target
     * entity for the suffix. Returns a dotted path like {@code "author.name"} when the entire
     * chunk decomposes through known relations, or {@code null} otherwise.
     */
    private QueryMethodParser.PathResolver buildPathResolver(String rootEntityFqn) {
        return (chunk, ignored) -> resolvePath(chunk, rootEntityFqn);
    }

    private String resolvePath(String camelChunk, String entityFqn) {
        EntityRegistry.EntityFacet facet = entityRegistry == null ? null : entityRegistry.get(entityFqn);
        if (facet == null || camelChunk.isEmpty()) return null;
        String lcFirst = Character.toLowerCase(camelChunk.charAt(0)) + camelChunk.substring(1);
        // Greedy from longest — favour the longer attribute match so "primaryAddress" beats "primary".
        for (int len = lcFirst.length(); len > 0; len--) {
            String head = lcFirst.substring(0, len);
            String path = facet.attrs().contains(head) ? pathFrom(head, camelChunk.substring(len), facet) : null;
            if (path != null) return path;
        }
        return null;
    }

    /** The path starting at attribute {@code head} of {@code facet} when {@code rest} of the chunk resolves from it. */
    private String pathFrom(String head, String rest, EntityRegistry.EntityFacet facet) {
        // Full-chunk match → terminal attribute (no further descent).
        if (rest.isEmpty()) return head;
        // Suffix exists → head must be a relation to descend.
        String targetFqn = facet.relations().get(head);
        if (targetFqn == null) return null;
        String tail = resolvePath(rest, targetFqn);
        return tail == null ? null : head + "." + tail;
    }

    /** @return the entity {@link TypeElement} backing {@code repo}, or {@code null} when it is not
     *  a {@code @Repository} extending {@code BasicRepository<E, K>} / {@code CrudRepository<E, K>}. */
    TypeElement entityTypeOf(TypeElement repo) {
        TypeArgs args = findEntityAndKey(repo);
        return args == null ? null : (TypeElement) args.entity.asElement();
    }

    /**
     * In-place emission (APT): the {@code Impl} is written in the repository's own package and
     * refers to the entity metamodel by its package-qualified name relative to that package.
     *
     * @return the fully-qualified name of the generated {@code Impl}, or {@code null} when
     *         {@code repo} is not a {@code @Repository}.
     */
    String writeIfRepository(TypeElement repo) throws IOException {
        TypeArgs args = findEntityAndKey(repo);
        if (args == null) return null;

        String pkg       = elements.getPackageOf(repo).getQualifiedName().toString();
        // Named after the binary name, with _ for $ (Outer_RepoImpl for a nested repository): two nested
        // repositories of the same simple name do not clash, no top-level class carries a $ in its name, and
        // MansartData / the CDI extension derive it the same way (Generated.implementationName, mansart#85).
        String binary    = elements.getBinaryName(repo).toString();
        String implName  = (pkg.isEmpty() ? binary : binary.substring(pkg.length() + 1)).replace('$', '_') + "Impl";
        // For nested repository interfaces (e.g. EnclosingTest.MyRepo), the simple name
        // alone won't resolve from a top-level generated Impl class. We compute the
        // access name relative to the package — for a top-level interface this is the
        // simple name; for a nested interface it's "EnclosingType.MyRepo".
        String repoFqn   = repo.getQualifiedName().toString();
        String repoRef   = pkg.isEmpty() ? repoFqn : repoFqn.substring(pkg.length() + 1);
        TypeElement entityType = (TypeElement) args.entity.asElement();
        String metamodel = MetamodelName.qualified(entityType);
        return emit(repo, args, pkg, implName, repoRef, metamodel);
    }

    /**
     * Relocated emission (Maven plugin / {@link ExternalRepositoryCodegen}): the {@code Impl} is
     * written into an application-owned package and refers to the (external) repository interface
     * and metamodel by their fully-qualified names, so it never shares a package with the
     * dependency jar that owns the {@code @Repository} (no Java Modules split package).
     *
     * @param targetPkg     application-owned package the {@code Impl} is emitted into
     * @param implName      simple name of the generated {@code Impl} class (collision-free)
     * @param metamodelFqn  fully-qualified name of the relocated metamodel (e.g. {@code app.gen._Book})
     * @return the fully-qualified name of the generated {@code Impl}, or {@code null} when
     *         {@code repo} is not a {@code @Repository}.
     */
    String writeRelocated(TypeElement repo, String targetPkg, String implName, String metamodelFqn)
            throws IOException {
        TypeArgs args = findEntityAndKey(repo);
        if (args == null) return null;
        String repoRef = repo.getQualifiedName().toString();
        return emit(repo, args, targetPkg, implName, repoRef, metamodelFqn);
    }

    private String emit(TypeElement repo, TypeArgs args, String pkg, String implName,
                        String repoRef, String metamodel) throws IOException {
        String fqn = pkg.isEmpty() ? implName : pkg + "." + implName;
        TypeElement entityType = (TypeElement) args.entity.asElement();
        emittedEntity = entityType;
        String entityFqn = entityType.getQualifiedName().toString();

        java.util.Set<String> attributeNames = collectAttributeNames(entityType);
        // M8-3i — path resolver: greedy split of CamelCase chunks against the cross-entity registry.
        QueryMethodParser.PathResolver pathResolver =
                buildPathResolver(entityType.getQualifiedName().toString());

        // Rendered in memory first: a method the processor cannot generate leaves no half-written source behind.
        java.io.StringWriter rendered = new java.io.StringWriter();
        try (PrintWriter w = new PrintWriter(rendered)) {
            if (!pkg.isEmpty()) {
                w.println("package " + pkg + ";");
                w.println();
            }
            w.println("import io.vidocq.jakartaee.mansart.data.core.RepositoryRuntime;");
            w.println("import jakarta.inject.Inject;");
            w.println("import jakarta.inject.Singleton;");
            w.println("import java.util.List;");
            w.println("import java.util.Optional;");
            // Conditional import for @Transactional when needed
            boolean classTransactional = hasAnnotation(repo, TRANSACTIONAL);
            boolean anyMethodTransactional = abstractMethods(repo).stream()
                    .anyMatch(m -> hasAnnotation(m, TRANSACTIONAL));
            if (classTransactional || anyMethodTransactional) {
                w.println("import jakarta.transaction.Transactional;");
            }
            w.println();
            w.println("/**");
            w.println(" * APT-generated CDI bean implementing the {@code @Repository} interface.");
            w.println(" * <p>The class is {@code @Singleton} (CDI pseudo-scope, no client proxy required)");
            w.println(" * and intentionally non-{@code final} so the container can subclass it to apply");
            w.println(" * Jakarta Interceptors — notably {@code @Transactional} inherited from the");
            w.println(" * {@code @Repository} interface (Jakarta Data 1.0 §X). Interception on a");
            w.println(" * pseudo-scoped bean works via direct subclassing of the implementation,");
            w.println(" * avoiding the normal-scope client-proxy validation pass.");
            w.println(" * <p>The repository is stateless — every call forwards to {@link RepositoryRuntime}.");
            w.println(" */");
            w.println(GeneratedMarker.LINE);
            w.println("@Singleton");
            if (classTransactional) {
                emitTransactionalAnnotation(w, repo, "");
            }
            w.println("public class " + implName + " implements " + repoRef + ", " + INVOKER + " {");
            w.println();
            w.println("    private final RepositoryRuntime runtime;");
            w.println();
            w.println("    @Inject");
            w.println("    public " + implName + "(RepositoryRuntime runtime) {");
            w.println("        this.runtime = runtime;");
            w.println(END_METHOD);
            w.println();

            for (ExecutableElement m : abstractMethods(repo)) {
                writeMethod(w, m, repo, metamodel, entityFqn, attributeNames, pathResolver);
            }
            writeInvoker(w, repo);

            w.println("}");
        }
        try (java.io.Writer source = sink.createSource(fqn)) {
            source.write(rendered.toString());
        }
        return fqn;
    }

    /**
     * The {@link RepositoryInvoker} of the implementation: each method {@code repo} declares, found by its name and
     * erased parameter types and run on {@code this} by a plain call (BUG-20261223-41). A tool such as the Vidocq dev
     * console runs them so without reflection, in a package neither opened nor exported. A checked exception the
     * method throws reaches the caller in an {@code UndeclaredThrowableException}.
     */
    private void writeInvoker(PrintWriter w, TypeElement repo) {
        w.println("    @Override");
        w.println("    @SuppressWarnings({\"unchecked\", \"rawtypes\", \"cast\"})");
        w.println("    public Object invoke(String method, Class<?>[] parameterTypes, Object[] arguments) {");
        for (ExecutableElement m : ElementFilter.methodsIn(repo.getEnclosedElements())) {
            if (!m.getModifiers().contains(Modifier.STATIC) && !m.getModifiers().contains(Modifier.PRIVATE)) {
                writeInvocation(w, m);
            }
        }
        w.println("        throw new IllegalArgumentException(\"" + repo.getQualifiedName()
                + " declares no method \" + method + java.util.Arrays.toString(parameterTypes));");
        w.println(END_METHOD);
        w.println();
    }

    /** The branch of {@link #writeInvoker} that runs {@code m}. */
    private void writeInvocation(PrintWriter w, ExecutableElement m) {
        List<? extends TypeMirror> declared = ((ExecutableType) m.asType()).getParameterTypes();
        StringBuilder classes = new StringBuilder();
        StringBuilder call = new StringBuilder("this.").append(m.getSimpleName()).append('(');
        for (int i = 0; i < declared.size(); i++) {
            String type = erasedName(declared.get(i));
            classes.append(i == 0 ? "" : ", ").append(type).append(".class");
            call.append(i == 0 ? "" : ", ").append('(').append(type).append(") arguments[").append(i).append(']');
        }
        call.append(')');
        boolean checked = !m.getThrownTypes().isEmpty();
        String indent = checked ? "                " : "            ";
        w.println("        if (\"" + m.getSimpleName() + "\".equals(method)"
                + " && java.util.Arrays.equals(parameterTypes, new Class<?>[] {" + classes + "})) {");
        if (checked) {
            w.println("            try {");
        }
        if (m.getReturnType().getKind() == TypeKind.VOID) {
            w.println(indent + call + ";");
            w.println(indent + "return null;");
        } else {
            w.println(indent + RETURN + call + ";");
        }
        if (checked) {
            w.println("            } catch (RuntimeException | Error unchecked) {");
            w.println("                throw unchecked;");
            w.println("            } catch (Throwable thrown) {");
            w.println("                throw new java.lang.reflect.UndeclaredThrowableException(thrown);");
            w.println("            }");
        }
        w.println("        }");
    }

    /** The source name of the erasure of {@code type}: {@code java.lang.Object} for a type variable, {@code int[]}. */
    private String erasedName(TypeMirror type) {
        TypeMirror erased = types.erasure(type);
        if (erased instanceof javax.lang.model.type.ArrayType array) {
            return erasedName(array.getComponentType()) + "[]";
        }
        if (erased instanceof DeclaredType declaredType && declaredType.asElement() instanceof TypeElement element) {
            return element.getQualifiedName().toString();
        }
        return erased.toString();
    }

    private void writeMethod(PrintWriter w, ExecutableElement m, TypeElement repo,
                             String metamodel, String entityFqn,
                             java.util.Set<String> attributeNames,
                             QueryMethodParser.PathResolver pathResolver) {
        ExecutableType resolved = (ExecutableType) types.asMemberOf((DeclaredType) repo.asType(), m);
        String name = m.getSimpleName().toString();
        TypeMirror returnType = resolved.getReturnType();
        List<? extends TypeMirror> paramTypes = resolved.getParameterTypes();

        // Emit @Transactional on the method override whenever the interface method carries it.
        // Even if the class already has a class-level @Transactional, the method-level annotation
        // may specify a different TxType (e.g. REQUIRES_NEW) — CDI interceptor binding uses the
        // most specific (method-level) annotation, so we must always reproduce it faithfully.
        if (hasAnnotation(m, TRANSACTIONAL)) {
            emitTransactionalAnnotation(w, m, "    ");
        }
        w.println(signature(m, resolved, name));

        String body = jdqlBody(m, returnType, metamodel, attributeNames, paramTypes);
        if (body == null) body = lifecycleBody(m, returnType, metamodel, entityFqn, repo);
        if (body == null) body = bodyFor(name, paramTypes, returnType, metamodel, entityFqn);
        if (body == null) body = derivedBody(name, returnType, metamodel, entityFqn, attributeNames, paramTypes,
                pathResolver);
        if (body == null) {
            // MANSART-002: never emit a runtime-throwing stub silently — surface it at build time so an
            // unresolved derived query (typo, unsupported keyword) is seen now, not on first invocation.
            // MANSART-030: an error by default, since the implementation is generated at build time; the
            // mansart.unresolvedMethods=warn processor option keeps the run-time stub.
            if (messager != null) {
                messager.printMessage(unresolvedMethods,
                        "Mansart could not derive a query for '"
                                + ((TypeElement) m.getEnclosingElement()).getQualifiedName() + "." + name
                                + "'; the generated method would throw UnsupportedOperationException at runtime."
                                + " Check the method name and attribute spelling, or write a @Query.", m);
            }
            w.println("        throw new UnsupportedOperationException(\""
                    + name + ": no matching CRUD or derived-query rule. Check method name and attribute spelling.\");");
        } else {
            w.println("        " + body);
        }
        w.println(END_METHOD);
        w.println();
    }

    /** The {@code @Override public} line implementing {@code m}, up to its opening brace. */
    private String signature(ExecutableElement m, ExecutableType resolved, String name) {
        StringBuilder sig = new StringBuilder("    @Override public ");
        appendTypeVariables(sig, resolved.getTypeVariables());
        sig.append(resolved.getReturnType()).append(' ').append(name).append('(');
        List<? extends TypeMirror> paramTypes = resolved.getParameterTypes();
        for (int i = 0; i < paramTypes.size(); i++) {
            if (i > 0) sig.append(", ");
            sig.append(paramTypes.get(i)).append(' ').append(p(i));
        }
        sig.append(')');
        List<? extends TypeMirror> thrown = m.getThrownTypes();
        for (int i = 0; i < thrown.size(); i++) {
            sig.append(i == 0 ? " throws " : ", ").append(thrown.get(i));
        }
        return sig.append(" {").toString();
    }

    private static void appendTypeVariables(StringBuilder sig,
                                            List<? extends javax.lang.model.type.TypeVariable> typeVars) {
        if (typeVars.isEmpty()) return;
        sig.append('<');
        for (int i = 0; i < typeVars.size(); i++) {
            if (i > 0) sig.append(", ");
            var tv = typeVars.get(i);
            sig.append(tv);
            var upper = tv.getUpperBound();
            if (upper != null && !upper.toString().equals("java.lang.Object")) {
                sig.append(" extends ").append(upper);
            }
        }
        sig.append("> ");
    }

    /**
     * The body of a derived query ({@code findByX}, {@code countByX}, …), or {@code null} when {@code name} is not
     * one. The {@code First} keyword keeps the first result, {@code First<N>} the first N (MANSART-013).
     */
    private String derivedBody(String name, TypeMirror returnType, String metamodel, String entityFqn,
                               java.util.Set<String> attributeNames, List<? extends TypeMirror> paramTypes,
                               QueryMethodParser.PathResolver pathResolver) {
        int[] firstN = {0};
        QueryMethodParser.QueryDescriptor desc = QueryMethodParser.parse(name, attributeNames, firstN, pathResolver);
        if (desc == null) return null;
        boolean paged = !paramTypes.isEmpty() && isPageRequest(paramTypes.get(paramTypes.size() - 1));
        boolean first = desc.op() == QueryMethodParser.Operation.FIND_ONE;
        if (paged || (!first && firstN[0] == 0)) {
            return derivedQueryBody(desc, returnType, metamodel, paramTypes);
        }
        var asFind = new QueryMethodParser.QueryDescriptor(QueryMethodParser.Operation.FIND, desc.predicates(),
                desc.combinator(), desc.orderBy());
        String query = derivedQueryBody(asFind, types.getDeclaredType(elements.getTypeElement(LIST)), metamodel,
                paramTypes);
        return "java.util.function.Supplier<java.util.List<" + entityFqn + ">> _query = () -> { " + query + " }; "
                + "java.util.List<" + entityFqn + "> _found = _query.get(); "
                + firstResults(returnType, first ? 1 : firstN[0]);
    }

    /** Returns, as {@code returnType}, the first {@code n} elements of the list {@code _found}. */
    private static String firstResults(TypeMirror returnType, int n) {
        String rt = returnType.toString();
        if (rt.startsWith(OPTIONAL)) return "return _found.stream().findFirst();";
        if (rt.startsWith(STREAM)) return "return _found.stream().limit(" + n + ");";
        if (rt.startsWith(LIST) || rt.startsWith(COLLECTION) || rt.startsWith(ITERABLE)) {
            return "return _found.stream().limit(" + n + ").toList();";
        }
        return "if (_found.isEmpty()) throw new jakarta.data.exceptions.EmptyResultException(\"No result\"); "
                + "return _found.get(0);";
    }

    /** Read {@code @jakarta.data.repository.Query("…")} from {@code m} and emit the body. */
    private String jdqlBody(ExecutableElement m, TypeMirror returnType, String metamodel,
                            java.util.Set<String> attributeNames, List<? extends TypeMirror> paramTypes) {
        String jdql = readQueryAnnotation(m);
        // The built-in repositories' @Find methods (findById, findAll…) have their own bodies (bodyFor).
        boolean builtIn = ((TypeElement) m.getEnclosingElement()).getQualifiedName().toString().startsWith("jakarta.data.");
        if (jdql == null && !builtIn && hasAnnotation(m, "jakarta.data.repository.Find")) jdql = findQuery(m, paramTypes);
        if (jdql == null) return null;

        TypeElement entityType = entityForRepo(m);
        String entitySimple = entityType == null ? "" : entityType.getSimpleName().toString();

        boolean trailingPageRequest = !paramTypes.isEmpty()
                && isPageRequest(paramTypes.get(paramTypes.size() - 1));
        boolean cursoredPage = isCursoredPageReturn(returnType);

        try {
            return JdqlParser.generateBody(jdql, m, metamodel, entitySimple, attributeNames,
                    returnType, new JdqlParser.Paging(trailingPageRequest, cursoredPage));
        } catch (JdqlParser.ParseException e) {
            throw new IllegalStateException((readQueryAnnotation(m) == null ? "@Find" : "@Query")
                    + " parse error on " + m.getSimpleName()
                    + ": " + e.getMessage() + " — JDQL: " + jdql, e);
        }
    }

    /**
     * The JDQL a {@code @Find} method stands for (mansart#41): each parameter equals the attribute its {@code @By}
     * names, else the attribute of its own name, all of them combined with {@code AND}; a trailing
     * {@code PageRequest} is left to the paging path; {@code @OrderBy} gives the {@code ORDER BY}. {@code null}, with
     * a warning, for a {@code Sort}, {@code Order} or {@code Limit} parameter, not supported yet.
     */
    private String findQuery(ExecutableElement m, List<? extends TypeMirror> paramTypes) {
        String where = findWhere(m, paramTypes);
        if (where == null) return null;
        String orderBy = findOrderBy(m);
        var jdql = new StringBuilder();
        if (!where.isEmpty()) jdql.append("WHERE ").append(where);
        if (!orderBy.isEmpty()) jdql.append(jdql.isEmpty() ? "" : " ").append("ORDER BY ").append(orderBy);
        return jdql.toString();
    }

    /** The {@code WHERE} condition of a {@code @Find} method, or {@code null} (warned) for an unsupported parameter. */
    private String findWhere(ExecutableElement m, List<? extends TypeMirror> paramTypes) {
        var where = new StringBuilder();
        var params = m.getParameters();
        for (int i = 0; i < params.size(); i++) {
            String type = paramTypes.get(i).toString().replaceAll("<.*", "");
            if (i == params.size() - 1 && isPageRequest(paramTypes.get(i))) continue;
            if (type.equals("jakarta.data.Sort") || type.equals("jakarta.data.Order") || type.equals("jakarta.data.Limit")
                    || type.equals("jakarta.data.Sort[]")) {
                if (messager != null) {
                    messager.printMessage(Diagnostic.Kind.WARNING, "Mansart does not support a " + type
                            + " parameter on a @Find method yet ("
                            + ((TypeElement) m.getEnclosingElement()).getQualifiedName() + "." + m.getSimpleName()
                            + "); use @OrderBy, or @Query with ORDER BY.", m);
                }
                return null;
            }
            if (!where.isEmpty()) where.append(" AND ");
            where.append(findAttribute(m, params.get(i))).append(" = ?").append(i + 1);
        }
        return where.toString();
    }

    /**
     * The attribute a {@code @Find} parameter is compared to: the one its {@code @By} names, the entity's id for
     * {@code @By(By.ID)} (MANSART-018), else the attribute of the parameter's own name (Jakarta Data 1.0 §4.3). A
     * parameter with neither, because the class file was compiled without {@code -parameters}, is an error: Mansart
     * does not guess the attribute, not even the entity's only one of that type (mansart#85).
     */
    private String findAttribute(ExecutableElement m, javax.lang.model.element.VariableElement param) {
        String attribute = annotationValue(param, "jakarta.data.repository.By");
        if (attribute == null) {
            if (withoutParameterNames(m)) throw new IllegalStateException(nameless(m));
            return param.getSimpleName().toString();
        }
        if (!attribute.equals("id(this)")) return attribute;
        TypeElement entity = entityForRepo(m);
        for (var member : entity.getEnclosedElements()) {
            if (member.getKind() == javax.lang.model.element.ElementKind.FIELD
                    && hasAnnotation(member, "jakarta.persistence.Id")) {
                return member.getSimpleName().toString();
            }
        }
        return "id";
    }

    /**
     * Whether {@code m} comes from a class file compiled without {@code -parameters} (mansart#40): javac then names
     * its parameters {@code arg0}, {@code arg1}… and a {@code @Find} cannot match them to attributes by name.
     */
    private boolean withoutParameterNames(ExecutableElement m) {
        javax.tools.JavaFileObject file = elements.getFileObjectOf(m.getEnclosingElement());
        if (file == null || file.getKind() != javax.tools.JavaFileObject.Kind.CLASS) return false;
        var params = m.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (!params.get(i).getSimpleName().contentEquals("arg" + i)) return false;
        }
        return !params.isEmpty();
    }

    private static String nameless(ExecutableElement m) {
        TypeElement repo = (TypeElement) m.getEnclosingElement();
        return "cannot implement " + repo.getQualifiedName() + "." + m.getSimpleName() + ": its parameters have no"
                + " names in the class file (the library was compiled without -parameters), so the attribute each"
                + " parameter is compared to is unknown. Annotate the parameters with @By, or compile the library"
                + " with -parameters.";
    }

    /** The {@code ORDER BY} list of a {@code @Find} method's {@code @OrderBy} annotations, in declaration order. */
    private String findOrderBy(ExecutableElement m) {
        var orderBy = new StringBuilder();
        for (var a : m.getAnnotationMirrors()) {
            String fqn = ((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().toString();
            if (fqn.equals("jakarta.data.repository.OrderBy")) {
                appendOrder(orderBy, a);
            } else if (fqn.equals("jakarta.data.repository.OrderBy.List")) {
                appendOrderList(orderBy, a);
            }
        }
        return orderBy.toString();
    }

    private void appendOrderList(StringBuilder orderBy, javax.lang.model.element.AnnotationMirror list) {
        for (var entry : elements.getElementValuesWithDefaults(list).entrySet()) {
            if (!entry.getKey().getSimpleName().contentEquals(VALUE)) continue;
            for (Object item : (List<?>) entry.getValue().getValue()) {
                appendOrder(orderBy, (javax.lang.model.element.AnnotationMirror)
                        ((javax.lang.model.element.AnnotationValue) item).getValue());
            }
        }
    }

    private void appendOrder(StringBuilder orderBy, javax.lang.model.element.AnnotationMirror a) {
        String attribute = null;
        boolean descending = false;
        for (var entry : elements.getElementValuesWithDefaults(a).entrySet()) {
            String key = entry.getKey().getSimpleName().toString();
            if (key.equals(VALUE)) attribute = String.valueOf(entry.getValue().getValue());
            if (key.equals("descending")) descending = Boolean.TRUE.equals(entry.getValue().getValue());
        }
        if (attribute == null) return;
        if (!orderBy.isEmpty()) orderBy.append(", ");
        orderBy.append(attribute).append(descending ? " DESC" : " ASC");
    }

    /** The {@code value} of {@code element}'s annotation {@code annotationFqn}, or {@code null} without one. */
    private String annotationValue(javax.lang.model.element.Element element, String annotationFqn) {
        for (var a : element.getAnnotationMirrors()) {
            String fqn = ((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().toString();
            if (!fqn.equals(annotationFqn)) continue;
            for (var entry : elements.getElementValuesWithDefaults(a).entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals(VALUE)) return String.valueOf(entry.getValue().getValue());
            }
        }
        return null;
    }

    private String readQueryAnnotation(ExecutableElement m) {
        for (var a : m.getAnnotationMirrors()) {
            String fqn = ((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().toString();
            if (!fqn.equals("jakarta.data.repository.Query")) continue;
            for (var entry : elements.getElementValuesWithDefaults(a).entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals(VALUE)) {
                    return (String) entry.getValue().getValue();
                }
            }
        }
        return null;
    }

    /** Returns the entity {@link TypeElement} from the enclosing repo's parent {@code BasicRepository<E, K>}. */
    private TypeElement entityForRepo(ExecutableElement m) {
        TypeElement repo = (TypeElement) m.getEnclosingElement();
        TypeArgs args = findEntityAndKey(repo);
        // A method inherited from an interface that is no repository (MANSART-022): the repository being written.
        return args == null ? emittedEntity : (TypeElement) args.entity().asElement();
    }

    private String lifecycleBody(ExecutableElement m, TypeMirror returnType,
                                 String metamodel, String entityFqn, TypeElement repo) {
        // Only fire for methods declared on the user's repo, not for inherited methods
        // (BasicRepository.save / delete carry @Save / @Delete in the spec, but their
        // semantics are upsert / silent-delete — handled by bodyFor by name).
        if (!m.getEnclosingElement().equals(repo)) return null;
        if (m.getParameters().size() != 1) return null;
        boolean isVoid = returnType.getKind() == javax.lang.model.type.TypeKind.VOID;
        if (isBatch(m.getParameters().get(0).asType())) {
            return batchLifecycleBody(m, returnType, metamodel, entityFqn);
        }
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Insert")) {
            return wrapReturn("runtime.insertStrict(" + metamodel + MODEL_CAST
                    + entityFqn + ") " + p(0) + ")", isVoid);
        }
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Update")) {
            return wrapReturn("runtime.updateStrict(" + metamodel + MODEL_CAST
                    + entityFqn + ") " + p(0) + ")", isVoid);
        }
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Save")) {
            return wrapReturn("runtime.save(" + metamodel + MODEL_CAST
                    + entityFqn + ") " + p(0) + ")", isVoid);
        }
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Delete")) {
            // Delete annotation: parameter is the entity to delete (strict, with @Version check).
            String call = "runtime.deleteStrict(" + metamodel + MODEL_CAST
                    + entityFqn + ") " + p(0) + ")";
            return isVoid ? call + ";" : call + "; return null;";
        }
        return null;
    }

    /** {@code true} for an array or an {@code Iterable} parameter: a lifecycle method on several entities. */
    private boolean isBatch(TypeMirror param) {
        if (param.getKind() == javax.lang.model.type.TypeKind.ARRAY) return true;
        TypeElement iterable = elements.getTypeElement(ITERABLE);
        return iterable != null && types.isAssignable(types.erasure(param), types.erasure(iterable.asType()));
    }

    /**
     * A lifecycle method on several entities (MANSART-016): the strict operation on each one, in order, returning
     * nothing, a list or an array of the results. {@code null} for a {@code @Delete} that returns a value.
     */
    private String batchLifecycleBody(ExecutableElement m, TypeMirror returnType, String metamodel,
                                      String entityFqn) {
        boolean isVoid = returnType.getKind() == javax.lang.model.type.TypeKind.VOID;
        String loop = "for (" + entityFqn + " _e : " + p(0) + ") ";
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Delete")) {
            return isVoid ? loop + "runtime.deleteStrict(" + metamodel + ".$MODEL, _e);" : null;
        }
        String op;
        if (hasJakartaAnnotation(m, "jakarta.data.repository.Insert")) op = "insertStrict";
        else if (hasJakartaAnnotation(m, "jakarta.data.repository.Update")) op = "updateStrict";
        else if (hasJakartaAnnotation(m, "jakarta.data.repository.Save")) op = "save";
        else return null;
        String call = "runtime." + op + "(" + metamodel + ".$MODEL, _e)";
        if (isVoid) return loop + call + ";";
        String collect = "var _out = new java.util.ArrayList<" + entityFqn + ">(); " + loop + "_out.add(" + call + "); ";
        if (returnType.getKind() == javax.lang.model.type.TypeKind.ARRAY) {
            return collect + "return _out.toArray(new " + entityFqn + "[0]);";
        }
        return collect + "return _out;";
    }

    private String wrapReturn(String call, boolean isVoid) {
        return isVoid ? call + ";" : RETURN + call + ";";
    }

    private boolean hasJakartaAnnotation(ExecutableElement m, String fqn) {
        for (var a : m.getAnnotationMirrors()) {
            if (((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().contentEquals(fqn)) {
                return true;
            }
        }
        return false;
    }

    private String derivedQueryBody(QueryMethodParser.QueryDescriptor d, TypeMirror returnType,
                                    String metamodel, List<? extends TypeMirror> paramTypes) {
        // Trailing PageRequest: split it off and dispatch to queryPage.
        boolean trailingPageRequest = !paramTypes.isEmpty()
                && isPageRequest(paramTypes.get(paramTypes.size() - 1));
        int predicateArity = trailingPageRequest ? paramTypes.size() - 1 : paramTypes.size();

        // Mixed predicates with at least one In(Collection): switch to runtime-built Where.
        if (anyInWithCollection(d.predicates(), paramTypes, predicateArity)) {
            return mixedInBody(d, returnType, metamodel, paramTypes, trailingPageRequest);
        }

        String where = renderWhere(d, metamodel);
        String orderBy = JdqlParser.withDynamicSorts(renderOrderBy(d, metamodel), metamodel, paramTypes);
        String args = "new java.lang.Object[]{" + renderArgsForPredicates(d.predicates()) + "}";

        if (trailingPageRequest && d.op() == QueryMethodParser.Operation.FIND) {
            String runtimeMethod = isCursoredPageReturn(returnType) ? "queryCursored" : "queryPage";
            return "return runtime." + runtimeMethod + "(" + metamodel + MODEL_ARG + where + ", " + orderBy
                    + ", " + p(paramTypes.size() - 1) + ", " + args + ");";
        }

        return switch (d.op()) {
            case FIND     -> findBody(returnType, metamodel, where, orderBy, args);
            case FIND_ONE -> RETURN_QUERY_ONE + metamodel + MODEL_ARG + where + ", " + args + ");";
            case COUNT    -> "return runtime.countWhere(" + metamodel + MODEL_ARG + where + ", " + args + ");";
            case EXISTS   -> "return runtime.existsWhere(" + metamodel + MODEL_ARG + where + ", " + args + ");";
            case DELETE   -> deleteBody(returnType, metamodel, where, args);
        };
    }

    private boolean anyInWithCollection(List<QueryMethodParser.Predicate> preds,
                                        List<? extends TypeMirror> paramTypes, int predicateArity) {
        int idx = 0;
        for (QueryMethodParser.Predicate p : preds) {
            if (idx >= predicateArity) return false;
            if (p.comparator() == QueryMethodParser.Comparator.IN
                    && isCollectionLike(paramTypes.get(idx))) return true;
            idx += paramConsumed(p);
        }
        return false;
    }

    private int paramConsumed(QueryMethodParser.Predicate p) {
        return switch (p.comparator()) {
            case BETWEEN              -> 2;
            case IS_NULL, IS_NOT_NULL -> 0;
            default                   -> 1;
        };
    }

    /**
     * Builds the {@code Where} AST and the args array at runtime so that {@code In(Collection)}
     * predicates can use the actual collection size for arity. Used whenever the method has at
     * least one {@code In} that takes a {@code Collection}.
     */
    private String mixedInBody(QueryMethodParser.QueryDescriptor d, TypeMirror returnType,
                               String metamodel, List<? extends TypeMirror> paramTypes,
                               boolean trailingPageRequest) {
        String pkg = WHERE_TYPE;
        StringBuilder sb = new StringBuilder();
        sb.append("java.util.List<").append(pkg).append("> _parts = new java.util.ArrayList<>(); ");
        sb.append("java.util.List<java.lang.Object> _args = new java.util.ArrayList<>(); ");

        String emptyReturn = emptyInReturn(d.op(), returnType);
        int idx = 0;
        for (QueryMethodParser.Predicate p : d.predicates()) {
            // M8-3i — paths route through PathResolver at runtime; flat attrs use static field.
            idx += appendMixedPredicate(sb, p, attrRef(metamodel, p.attribute()), idx, paramTypes, emptyReturn);
        }

        String combine = d.combinator() == QueryMethodParser.Combinator.AND ? "and" : "or";
        sb.append(pkg).append(" _w = _parts.size() == 1 ? _parts.get(0) : ")
          .append(pkg).append('.').append(combine).append("(_parts.toArray(new ").append(pkg).append("[0])); ");
        sb.append("Object[] _xs = _args.toArray(); ");

        String orderBy = JdqlParser.withDynamicSorts(renderOrderBy(d, metamodel), metamodel, paramTypes);
        if (trailingPageRequest && d.op() == QueryMethodParser.Operation.FIND) {
            String rt = isCursoredPageReturn(returnType) ? "queryCursored" : "queryPage";
            sb.append("return runtime.").append(rt).append('(').append(metamodel).append(".$MODEL, _w, ")
              .append(orderBy).append(", ").append(p(paramTypes.size() - 1)).append(", _xs);");
            return sb.toString();
        }
        return switch (d.op()) {
            case FIND     -> sb.append(findBody(returnType, metamodel, "_w", orderBy, "_xs")).toString();
            case FIND_ONE -> sb.append(RETURN_QUERY_ONE).append(metamodel).append(MODEL_WHERE_ARGS).toString();
            case COUNT    -> sb.append("return runtime.countWhere(").append(metamodel).append(MODEL_WHERE_ARGS).toString();
            case EXISTS   -> sb.append("return runtime.existsWhere(").append(metamodel).append(MODEL_WHERE_ARGS).toString();
            case DELETE   -> sb.append(deleteBody(returnType, metamodel, "_w", "_xs")).toString();
        };
    }

    /**
     * Appends the {@code _parts} / {@code _args} statements of one predicate, reading from parameter {@code idx};
     * returns how many parameters it consumes. M7-28 — same wrapping logic as predicateExpr: comparator →
     * IgnoreCase → Not.
     */
    private int appendMixedPredicate(StringBuilder sb, QueryMethodParser.Predicate p, String attr, int idx,
                                     List<? extends TypeMirror> paramTypes, String emptyReturn) {
        String paramName = p(idx);
        switch (p.comparator()) {
            case IN -> {
                if (isCollectionLike(paramTypes.get(idx))) {
                    sb.append("java.util.Collection<?> _col").append(idx)
                      .append(" = (java.util.Collection<?>) ").append(paramName).append("; ");
                    sb.append("if (_col").append(idx).append(".isEmpty()) ").append(emptyReturn).append(' ');
                    appendPart(sb, p, "In(" + attr + ", _col" + idx + ".size()");
                    sb.append("for (Object _v : _col").append(idx).append(") _args.add(_v); ");
                } else {
                    appendPart(sb, p, "In(" + attr + ", 1");
                    sb.append(ADD_ARG).append(paramName).append("); ");
                }
                return 1;
            }
            case BETWEEN -> {
                appendPart(sb, p, "Between(" + attr);
                sb.append(ADD_ARG).append(p(idx)).append("); _args.add(").append(p(idx + 1)).append("); ");
                return 2;
            }
            case IS_NULL, EMPTY -> {
                appendPart(sb, p, "IsNull(" + attr);
                return 0;
            }
            case IS_NOT_NULL, NOT_EMPTY -> {
                appendPart(sb, p, "IsNotNull(" + attr);
                return 0;
            }
            case TRUE, FALSE -> {
                appendPart(sb, p, "Eq(" + attr);
                sb.append("_args.add(java.lang.Boolean.").append(p.comparator()).append("); ");
                return 0;
            }
            case CONTAINS, STARTS_WITH, ENDS_WITH -> {
                appendPart(sb, p, "Like(" + attr);
                sb.append(ADD_ARG).append(argFor(p.comparator(), idx)).append("); ");
                return 1;
            }
            default -> {
                appendPart(sb, p, comparatorClass(p.comparator()) + '(' + attr);
                sb.append(ADD_ARG).append(paramName).append("); ");
                return 1;
            }
        }
    }

    /** {@code _parts.add(new Where.<whereCall>));}, the predicate wrapped by its IgnoreCase / Not flags. */
    private void appendPart(StringBuilder sb, QueryMethodParser.Predicate p, String whereCall) {
        String partExpr = wrapIgnoreCaseAndNot("new " + WHERE_TYPE + '.' + whereCall + ')', p, WHERE_TYPE);
        sb.append(ADD_PART).append(partExpr).append("); ");
    }

    /** M7-28 — wraps a Where expression with IgnoreCase and/or Not according to predicate flags. */
    private String wrapIgnoreCaseAndNot(String inner, QueryMethodParser.Predicate p, String pkg) {
        String e = inner;
        if (p.ignoreCase()) e = "new " + pkg + ".IgnoreCase(" + e + ")";
        if (p.negated())    e = "new " + pkg + ".Not(" + e + ")";
        return e;
    }

    private String comparatorClass(QueryMethodParser.Comparator c) {
        return switch (c) {
            case EQ     -> "Eq";
            case NOT_EQ -> "NotEq";
            case LT     -> "Lt";
            case LTE    -> "Lte";
            case GT     -> "Gt";
            case GTE    -> "Gte";
            case LIKE   -> "Like";
            default     -> throw new IllegalStateException("unsupported comparator " + c);
        };
    }

    private String emptyInReturn(QueryMethodParser.Operation op, TypeMirror rt) {
        return switch (op) {
            case FIND -> {
                String s = rt.toString();
                if (s.startsWith(OPTIONAL))            yield "return java.util.Optional.empty();";
                if (s.startsWith(STREAM))       yield "return java.util.stream.Stream.empty();";
                if (s.startsWith(LIST)
                        || s.startsWith(COLLECTION)
                        || s.startsWith(ITERABLE))      yield "return java.util.List.of();";
                yield "throw new io.vidocq.jakartaee.mansart.data.core.MansartDataException(\"empty In with single-entity return\");";
            }
            case FIND_ONE -> "return java.util.Optional.empty();";
            case COUNT    -> "return 0L;";
            case EXISTS   -> "return false;";
            case DELETE   -> switch (rt.getKind()) {
                case VOID -> "return;";
                case INT  -> "return 0;";
                default   -> "return 0L;";
            };
        };
    }

    private boolean isCollectionLike(TypeMirror t) {
        String s = types.erasure(t).toString();
        return s.equals(COLLECTION) || s.equals(LIST) || s.equals("java.util.Set")
                || s.equals(ITERABLE);
    }

    private boolean isPageRequest(TypeMirror t) {
        return types.erasure(t).toString().equals("jakarta.data.page.PageRequest");
    }

    private boolean isOrder(TypeMirror t) {
        return types.erasure(t).toString().equals("jakarta.data.Order");
    }

    private boolean isCursoredPageReturn(TypeMirror t) {
        return t.toString().startsWith("jakarta.data.page.CursoredPage");
    }

    private String findBody(TypeMirror returnType, String metamodel, String where, String orderBy, String args) {
        String rt = returnType.toString();
        String list = "runtime.queryList(" + metamodel + MODEL_ARG + where + ", " + orderBy + ", " + args + ")";
        if (rt.startsWith(OPTIONAL)) {
            return RETURN_QUERY_ONE + metamodel + MODEL_ARG + where + ", " + args + ");";
        }
        if (rt.startsWith(STREAM))    return RETURN + list + ".stream();";
        if (rt.startsWith(LIST))             return RETURN + list + ";";
        if (rt.startsWith(COLLECTION))       return RETURN + list + ";";
        if (rt.startsWith(ITERABLE))         return RETURN + list + ";";
        // Single-entity return → use queryOne and unwrap (throws if missing per Jakarta Data semantics)
        return RETURN_QUERY_ONE + metamodel + MODEL_ARG + where + ", " + args
                + ").orElseThrow(() -> new jakarta.data.exceptions.EmptyResultException(\"No result\"));";
    }

    private String deleteBody(TypeMirror returnType, String metamodel, String where, String args) {
        String call = "runtime.deleteWhere(" + metamodel + MODEL_ARG + where + ", " + args + ")";
        return switch (returnType.getKind()) {
            case VOID -> call + ";";
            case LONG -> RETURN + call + ";";
            case INT  -> "return (int) " + call + ";";
            default   -> RETURN + call + ";";
        };
    }

    private String renderWhere(QueryMethodParser.QueryDescriptor d, String metamodel) {
        if (d.predicates().isEmpty()) return "io.vidocq.jakartaee.mansart.data.dialect.Where.ALWAYS_TRUE";
        if (d.predicates().size() == 1) return predicateExpr(d.predicates().get(0), metamodel);
        StringBuilder sb = new StringBuilder();
        sb.append("io.vidocq.jakartaee.mansart.data.dialect.Where.")
          .append(d.combinator() == QueryMethodParser.Combinator.AND ? "and" : "or")
          .append('(');
        for (int i = 0; i < d.predicates().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(predicateExpr(d.predicates().get(i), metamodel));
        }
        sb.append(')');
        return sb.toString();
    }

    /**
     * M8-3i — emit an Attribute reference. Flat names map to {@code metamodel.attr} (compile-time
     * static field); dotted paths route through {@code PathResolver.resolve(model, "a.b.c")}
     * which returns a {@code JoinedAttribute} for the dialect to render with INNER JOIN aliasing.
     */
    private static String attrRef(String metamodel, String attr) {
        if (attr.indexOf('.') < 0) return metamodel + "." + attr;
        return "io.vidocq.jakartaee.mansart.data.core.PathResolver.resolve(" + metamodel + ".$MODEL, \"" + attr + "\")";
    }

    private String predicateExpr(QueryMethodParser.Predicate p, String metamodel) {
        // M8-3i — paths (a.b.c) route through PathResolver at runtime; flat attrs use the
        // compile-time static field reference.
        String attr = attrRef(metamodel, p.attribute());
        String pkg = WHERE_TYPE;
        String inner = switch (p.comparator()) {
            case EQ        -> "new " + pkg + ".Eq(" + attr + ")";
            case NOT_EQ    -> "new " + pkg + ".NotEq(" + attr + ")";
            case LT        -> "new " + pkg + ".Lt(" + attr + ")";
            case LTE       -> "new " + pkg + ".Lte(" + attr + ")";
            case GT        -> "new " + pkg + ".Gt(" + attr + ")";
            case GTE       -> "new " + pkg + ".Gte(" + attr + ")";
            case LIKE      -> "new " + pkg + LIKE_OPEN + attr + ")";
            case BETWEEN   -> "new " + pkg + ".Between(" + attr + ")";
            case IN        -> "new " + pkg + ".In(" + attr + ", 1)"; // arity refined when caller passes a List — M3c
            case IS_NULL    -> "new " + pkg + IS_NULL_OPEN + attr + ")";
            case IS_NOT_NULL -> "new " + pkg + IS_NOT_NULL_OPEN + attr + ")";
            // M7-28 — wildcards materialised in renderArgsForPredicates; the predicate
            // itself is a plain Like.
            case CONTAINS, STARTS_WITH, ENDS_WITH -> "new " + pkg + LIKE_OPEN + attr + ")";
            // M7-28 — TRUE/FALSE: same Eq predicate, args populated with Boolean literal.
            case TRUE, FALSE                      -> "new " + pkg + ".Eq(" + attr + ")";
            case EMPTY                             -> "new " + pkg + IS_NULL_OPEN + attr + ")";
            case NOT_EMPTY                         -> "new " + pkg + IS_NOT_NULL_OPEN + attr + ")";
        };
        // M7-28 — IgnoreCase wraps the inner predicate so the dialect emits LOWER(col) <op> LOWER(?).
        // Done BEFORE Not so the SQL renders as NOT (LOWER(col) <op> LOWER(?)).
        if (p.ignoreCase()) {
            inner = "new " + pkg + ".IgnoreCase(" + inner + ")";
        }
        if (p.negated()) {
            inner = "new " + pkg + ".Not(" + inner + ")";
        }
        return inner;
    }

    private String renderOrderBy(QueryMethodParser.QueryDescriptor d, String metamodel) {
        if (d.orderBy().isEmpty()) return "io.vidocq.jakartaee.mansart.data.dialect.OrderBy.NONE";
        StringBuilder sb = new StringBuilder("new io.vidocq.jakartaee.mansart.data.dialect.OrderBy(java.util.List.of(");
        for (int i = 0; i < d.orderBy().size(); i++) {
            if (i > 0) sb.append(", ");
            QueryMethodParser.Order o = d.orderBy().get(i);
            sb.append("io.vidocq.jakartaee.mansart.data.dialect.OrderBy.Order.")
              .append(o.asc() ? "asc" : "desc")
              .append('(').append(attrRef(metamodel, o.attribute())).append(')');
        }
        sb.append("))");
        return sb.toString();
    }

    /**
     * M7-28 — emits the bound-args list expression for a sequence of predicates, materialising:
     * <ul>
     *   <li>{@code CONTAINS} → {@code "%" + p<i> + "%"}</li>
     *   <li>{@code STARTS_WITH} → {@code p<i> + "%"}</li>
     *   <li>{@code ENDS_WITH} → {@code "%" + p<i>}</li>
     *   <li>{@code TRUE} / {@code FALSE} → {@code Boolean.TRUE} / {@code Boolean.FALSE} (no method param)</li>
     *   <li>{@code IS_NULL} / {@code IS_NOT_NULL} / {@code EMPTY} / {@code NOT_EMPTY} → no arg</li>
     *   <li>{@code BETWEEN} → two parameter refs</li>
     *   <li>everything else → one parameter ref</li>
     * </ul>
     * The parameter index advances only when a real method parameter is consumed.
     */
    private String renderArgsForPredicates(List<QueryMethodParser.Predicate> preds) {
        List<String> args = new java.util.ArrayList<>(preds.size());
        int paramIdx = 0;
        for (QueryMethodParser.Predicate pr : preds) {
            String arg = argFor(pr.comparator(), paramIdx);
            if (arg != null) args.add(arg);
            paramIdx += parametersOf(pr.comparator());
        }
        return String.join(", ", args);
    }

    /** The value expression(s) a predicate binds, reading from parameter {@code idx}; {@code null} for none. */
    private String argFor(QueryMethodParser.Comparator comparator, int idx) {
        return switch (comparator) {
            case CONTAINS    -> "\"%\" + " + p(idx) + " + \"%\"";
            case STARTS_WITH -> p(idx) + " + \"%\"";
            case ENDS_WITH   -> "\"%\" + " + p(idx);
            case TRUE        -> "java.lang.Boolean.TRUE";
            case FALSE       -> "java.lang.Boolean.FALSE";
            case BETWEEN     -> p(idx) + ", " + p(idx + 1);
            case IS_NULL, IS_NOT_NULL, EMPTY, NOT_EMPTY -> null;
            default          -> p(idx);
        };
    }

    /** How many method parameters a predicate consumes. */
    private static int parametersOf(QueryMethodParser.Comparator comparator) {
        return switch (comparator) {
            case BETWEEN -> 2;
            case TRUE, FALSE, IS_NULL, IS_NOT_NULL, EMPTY, NOT_EMPTY -> 0;
            default -> 1;
        };
    }

    private java.util.Set<String> collectAttributeNames(TypeElement entity) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (var member : entity.getEnclosedElements()) {
            if (member.getKind() == javax.lang.model.element.ElementKind.FIELD
                    && !member.getModifiers().contains(javax.lang.model.element.Modifier.STATIC)
                    && !member.getModifiers().contains(javax.lang.model.element.Modifier.TRANSIENT)
                    && PluralAttributes.kind((javax.lang.model.element.VariableElement) member, elements, types)
                            == null) {
                names.add(member.getSimpleName().toString());
            }
        }
        return names;
    }

    private String bodyFor(String name, List<? extends TypeMirror> paramTypes,
                           TypeMirror returnType, String metamodel, String entityFqn) {
        int arity = paramTypes.size();
        boolean isVoid = returnType.getKind() == javax.lang.model.type.TypeKind.VOID;
        boolean returnsStream = returnType.toString().startsWith(STREAM);
        return switch (name) {
            case "save"        -> arity == 1 ? saveBody(metamodel, entityFqn) : null;
            case "saveAll"     -> arity == 1 ? saveAllBody(metamodel, entityFqn) : null;
            case "findById"    -> arity == 1 ? "return runtime.findById(" + metamodel + MODEL_ARG + p(0) + ");" : null;
            case "findAll" -> {
                if (arity == 0) yield findAllBody(metamodel, returnsStream);
                if (arity == 2 && isPageRequest(paramTypes.get(0)) && isOrder(paramTypes.get(1))) {
                    yield "return runtime.queryPage(" + metamodel + MODEL_ARG
                            + "io.vidocq.jakartaee.mansart.data.dialect.Where.ALWAYS_TRUE, "
                            + "runtime.toOrderBy(" + metamodel + MODEL_ARG + p(1) + "), "
                            + p(0) + ", new java.lang.Object[0]);";
                }
                if (arity == 1 && isPageRequest(paramTypes.get(0))) {
                    yield "return runtime.queryPage(" + metamodel + MODEL_ARG
                            + "io.vidocq.jakartaee.mansart.data.dialect.Where.ALWAYS_TRUE, "
                            + "io.vidocq.jakartaee.mansart.data.dialect.OrderBy.NONE, "
                            + p(0) + ", new java.lang.Object[0]);";
                }
                yield null;
            }
            case "deleteById"  -> arity == 1 ? simpleVoidOrBool("deleteById", metamodel, isVoid) : null;
            case "delete"      -> arity == 1 ? deleteEntityBody(metamodel, entityFqn, isVoid) : null;
            case "deleteAll" -> {
                if (arity == 0) yield "for (var e : runtime.findAll(" + metamodel + ".$MODEL)) runtime.delete("
                        + metamodel + ".$MODEL, e);";
                if (arity == 1) yield "for (var e : " + p(0) + ") runtime.delete(" + metamodel + MODEL_CAST
                        + entityFqn + ") e);";
                yield null;
            }
            case "count"       -> arity == 0 ? "return runtime.count(" + metamodel + ".$MODEL);" : null;
            case "existsById"  -> arity == 1 ? "return runtime.existsById(" + metamodel + MODEL_ARG + p(0) + ");" : null;
            default            -> arity == 1 ? crudBody(name, returnType, metamodel, entityFqn) : null;
        };
    }

    /** The strict runtime operation behind a {@code CrudRepository} method name, or {@code null}. */
    private static String crudOperation(String name) {
        return switch (name) {
            case "insert", "insertAll" -> "insertStrict";
            case "update", "updateAll" -> "updateStrict";
            default -> null;
        };
    }

    /**
     * The methods {@code CrudRepository} adds to {@code BasicRepository} (MANSART-017): {@code <S extends T> S
     * insert(S)}, {@code update(S)} and their {@code List<S>} forms {@code insertAll} and {@code updateAll}.
     */
    private String crudBody(String name, TypeMirror returnType, String metamodel, String entityFqn) {
        String op = crudOperation(name);
        if (op == null) return null;
        if (!name.endsWith("All")) {
            String s = returnType.toString();
            return "@SuppressWarnings(\"unchecked\") " + s + " _r = (" + s + ") runtime." + op + "(" + metamodel
                    + MODEL_CAST + entityFqn + ") " + p(0) + "); return _r;";
        }
        if (!(returnType instanceof DeclaredType list) || list.getTypeArguments().size() != 1) return null;
        String s = list.getTypeArguments().get(0).toString();
        return "var _out = new java.util.ArrayList<" + s + ">(); for (" + s + " _e : " + p(0) + ") { "
                + "@SuppressWarnings(\"unchecked\") " + s + " _r = (" + s + ") runtime." + op + "(" + metamodel
                + MODEL_CAST + entityFqn + ") _e); _out.add(_r); } return _out;";
    }

    private String saveBody(String metamodel, String entityFqn) {
        // <S extends T> S save(S e) → runtime.save is typed on T; widen in, unchecked-cast out.
        return "@SuppressWarnings(\"unchecked\") S r = (S) runtime.save(" + metamodel
                + MODEL_CAST + entityFqn + ") " + p(0) + "); return r;";
    }

    private String findAllBody(String metamodel, boolean returnsStream) {
        String call = "runtime.findAll(" + metamodel + ".$MODEL)";
        return returnsStream ? RETURN + call + ".stream();" : RETURN + call + ";";
    }

    private String simpleVoidOrBool(String op, String metamodel, boolean isVoid) {
        String call = "runtime." + op + "(" + metamodel + MODEL_ARG + p(0) + ")";
        return isVoid ? call + ";" : RETURN + call + ";";
    }

    private String p(int idx) { return "arg" + idx; }

    private String saveAllBody(String metamodel, String entityFqn) {
        return "var out = new java.util.ArrayList<S>(); for (S e : " + p(0)
                + ") { @SuppressWarnings(\"unchecked\") S r = (S) runtime.save(" + metamodel
                + MODEL_CAST + entityFqn + ") e); out.add(r); } return out;";
    }

    private String deleteEntityBody(String metamodel, String entityFqn, boolean isVoid) {
        String call = "runtime.delete(" + metamodel + MODEL_CAST + entityFqn + ") " + p(0) + ")";
        return isVoid ? call + ";" : RETURN + call + ";";
    }

    /* ---------- @Transactional propagation helpers ---------- */

    /**
     * Returns true if {@code element} (a {@link TypeElement} or {@link ExecutableElement}) carries
     * the annotation identified by {@code annotationFqn}.
     */
    private boolean hasAnnotation(javax.lang.model.element.Element element, String annotationFqn) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement())
                    .getQualifiedName().contentEquals(annotationFqn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emits the {@code @Transactional} annotation found on {@code element}, preserving its
     * {@code value()}, {@code rollbackOn()}, and {@code dontRollbackOn()} attributes if present.
     * {@code indent} is prepended to the emitted line (e.g. {@code ""} for class-level,
     * {@code "    "} for method-level).
     *
     * <p>Only explicitly set attributes (not defaults) are reproduced, so {@code @Transactional}
     * without attributes emits as {@code @Transactional} and one with {@code REQUIRES_NEW} emits
     * as {@code @Transactional(value = Transactional.TxType.REQUIRES_NEW)}.
     */
    private void emitTransactionalAnnotation(PrintWriter w,
                                             javax.lang.model.element.Element element,
                                             String indent) {
        for (var mirror : element.getAnnotationMirrors()) {
            TypeElement annType = (TypeElement) mirror.getAnnotationType().asElement();
            if (!annType.getQualifiedName().contentEquals(TRANSACTIONAL)) continue;

            // Only iterate over explicitly set values (mirror.getElementValues() excludes defaults).
            java.util.List<String> parts = new java.util.ArrayList<>();
            for (var entry : mirror.getElementValues().entrySet()) {
                String attrName = entry.getKey().getSimpleName().toString();
                javax.lang.model.element.AnnotationValue av = entry.getValue();
                switch (attrName) {
                    case VALUE -> parts.add(VALUE + " = " + renderAnnotationValue(av));
                    case "rollbackOn" -> parts.add("rollbackOn = " + renderAnnotationValue(av));
                    case "dontRollbackOn" -> parts.add("dontRollbackOn = " + renderAnnotationValue(av));
                    default -> { /* no other member of @Transactional is reproduced */ }
                }
            }
            String attrs = parts.isEmpty() ? "" : "(" + String.join(", ", parts) + ")";
            w.println(indent + "@Transactional" + attrs);
            return;
        }
    }

    /**
     * Renders an {@link javax.lang.model.element.AnnotationValue} as a Java source string
     * that is safe to embed in generated code.
     *
     * <ul>
     *   <li>Enum constant → {@code TypeSimpleName.CONSTANT} (e.g. {@code Transactional.TxType.REQUIRES_NEW})</li>
     *   <li>Class literal → {@code Fqn.class}</li>
     *   <li>Array → {@code {elem1, elem2, …}}</li>
     *   <li>String, primitive, annotation → delegated to {@code av.toString()}</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private String renderAnnotationValue(javax.lang.model.element.AnnotationValue av) {
        Object value = av.getValue();
        if (value instanceof javax.lang.model.element.VariableElement ve) {
            // Enum constant — emit as EnclosingType.CONSTANT using the enclosing type's simple name
            // so the generated import statement (e.g. `import jakarta.transaction.Transactional;`)
            // resolves it correctly without a separate import for the nested TxType enum.
            TypeElement enclosing = (TypeElement) ve.getEnclosingElement();
            // Walk up to find the top-level enclosing type name (e.g. Transactional for TxType).
            String typePath = buildRelativeTypePath(enclosing);
            return typePath + "." + ve.getSimpleName();
        }
        if (value instanceof TypeMirror tm) {
            return tm + ".class";
        }
        if (value instanceof java.util.List<?> list) {
            var items = (java.util.List<? extends javax.lang.model.element.AnnotationValue>) list;
            if (items.isEmpty()) return "{}";
            if (items.size() == 1) return renderAnnotationValue(items.get(0));
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(renderAnnotationValue(items.get(i)));
            }
            return sb.append("}").toString();
        }
        // String, primitives, nested annotations: toString() is correct source syntax.
        return av.toString();
    }

    /**
     * Builds a relative type path for a {@link TypeElement} using only the simple names of the
     * enclosing type chain, stopping at the top-level (package-level) class.
     * Example: {@code jakarta.transaction.Transactional.TxType} → {@code "Transactional.TxType"}.
     */
    private static String buildRelativeTypePath(TypeElement te) {
        java.util.Deque<String> parts = new java.util.ArrayDeque<>();
        javax.lang.model.element.Element current = te;
        while (current instanceof TypeElement t) {
            parts.addFirst(t.getSimpleName().toString());
            current = t.getEnclosingElement();
        }
        return String.join(".", parts);
    }

    /* ---------- helpers ---------- */

    private List<ExecutableElement> abstractMethods(TypeElement repo) {
        List<ExecutableElement> out = new java.util.ArrayList<>();
        for (var member : elements.getAllMembers(repo)) {
            if (member instanceof ExecutableElement e
                    && e.getKind() == javax.lang.model.element.ElementKind.METHOD
                    && e.getModifiers().contains(javax.lang.model.element.Modifier.ABSTRACT)
                    && !e.getModifiers().contains(javax.lang.model.element.Modifier.STATIC)
                    && !e.getModifiers().contains(javax.lang.model.element.Modifier.DEFAULT)) {
                if (member.getEnclosingElement() instanceof TypeElement enc
                        && enc.getQualifiedName().contentEquals("java.lang.Object")) continue;
                out.add(e);
            }
        }
        // Rewrite parameter names to argN (we lose original names through the API anyway when
        // generating signatures using TypeMirror.toString()). The generator above already uses
        // arg0/arg1 — but the printed signature must match. We override by remapping in writeMethod.
        return out;
    }

    /** Walk the supertype chain looking for {@code BasicRepository<T, K>} or {@code CrudRepository<T, K>}. */
    private TypeArgs findEntityAndKey(TypeElement repo) {
        for (TypeMirror itf : allInterfaces(repo)) {
            if (itf instanceof DeclaredType dt
                    && dt.asElement() instanceof TypeElement te) {
                String fqn = te.getQualifiedName().toString();
                if ((fqn.equals(BASIC_REPOSITORY) || fqn.equals(CRUD_REPOSITORY) || fqn.equals(DATA_REPOSITORY))
                        && dt.getTypeArguments().size() >= 2) {
                    TypeMirror entity = dt.getTypeArguments().get(0);
                    TypeMirror id     = dt.getTypeArguments().get(1);
                    if (entity instanceof DeclaredType e) return new TypeArgs(e, id);
                }
            }
        }
        return null;
    }

    private List<TypeMirror> allInterfaces(TypeElement repo) {
        List<TypeMirror> out = new java.util.ArrayList<>();
        collectInterfaces(repo.asType(), out);
        return out;
    }

    private void collectInterfaces(TypeMirror t, List<TypeMirror> out) {
        if (!(t instanceof DeclaredType)) return;
        out.add(t);
        for (TypeMirror s : types.directSupertypes(t)) {
            collectInterfaces(s, out);
        }
    }

    private record TypeArgs(DeclaredType entity, TypeMirror id) {}
}
