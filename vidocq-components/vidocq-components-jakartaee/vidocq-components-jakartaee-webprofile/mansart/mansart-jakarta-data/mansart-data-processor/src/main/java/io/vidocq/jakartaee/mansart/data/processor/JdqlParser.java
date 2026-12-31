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

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Hand-rolled recursive-descent parser for the subset of Jakarta Data Query Language (JDQL)
 * supported in M5-1:
 *
 * <pre>
 *   [FROM &lt;EntitySimpleName&gt;] [WHERE &lt;expr&gt;] [ORDER BY &lt;orderItem&gt; (, &lt;orderItem&gt;)*]
 *
 *   expr    := orExpr
 *   orExpr  := andExpr ('OR' andExpr)*
 *   andExpr := unary  ('AND' unary)*
 *   unary   := 'NOT' unary | primary
 *   primary := '(' expr ')'
 *            | attr 'IS' 'NOT'? 'NULL'
 *            | attr 'BETWEEN' arg 'AND' arg
 *            | attr ('=' | '&lt;&gt;' | '!=' | '&lt;' | '&lt;=' | '&gt;' | '&gt;=' | 'LIKE') arg
 *
 *   arg     := ':'IDENT | '?'NUMBER
 * </pre>
 *
 * <p>The parser is invoked at APT time, validates attribute names against the entity, and emits
 * a Java statement string that {@link RepositoryWriter} drops into the generated method body.
 */
final class JdqlParser {

    private static final String WHERE = "WHERE";
    private static final String BETWEEN = "BETWEEN";
    private static final String PROJECTED_LIST = "var _list = runtime.projectColumn(";
    private static final String MODEL_ARG = ".$MODEL, ";
    private static final String CLASS_WHERE_ARGS = ".class, _w, _ob, _xs); ";
    private static final String WHERE_VAR = "io.vidocq.jakartaee.mansart.data.dialect.Where _w = ";
    private static final String ARGS_VAR = "java.lang.Object[] _xs = new java.lang.Object[]{";
    private static final String EXTENDS_WILDCARD = "? extends ";
    private static final String SUPER_WILDCARD = "? super ";
    private static final String OBJECT_ARRAY = "java.lang.Object[]";
    private static final String FUNC_OPEN = ".Func(\"";
    private static final String RETURN_COUNT_WHERE = "return runtime.countWhere(";
    private static final String MODEL_WHERE_ARGS = ".$MODEL, _w, _xs);";

    private JdqlParser() {}

    /**
     * How a query method pages: it ends with a {@code PageRequest} parameter, and it returns a {@code CursoredPage}.
     */
    record Paging(boolean trailingPageRequest, boolean cursoredPageReturn) {}

    /** Emits the body for a {@code @Query} method. */
    static String generateBody(String jdql, ExecutableElement method, String metamodel,
                               String entitySimpleName, Set<String> attributeNames,
                               TypeMirror returnType, Paging paging) {
        boolean trailingPageRequest = paging.trailingPageRequest();
        boolean isCursoredPageReturn = paging.cursoredPageReturn();
        Map<String, Integer> nameToIdx = new HashMap<>();
        for (int i = 0; i < method.getParameters().size(); i++) {
            nameToIdx.put(queryParameterName(method.getParameters().get(i)), i);
        }

        // M8-1f — pre-validate via the runtime AST parser, which supports the full grammar
        // (Expr/ExprFunc/ExprBin in SET RHS). If parsing succeeds and the statement is an UPDATE
        // with any non-trivial SET RHS (anything other than a plain ArgRef), route the body
        // through the runtime fallback {@code JdqlExecutor.executeJdql} that re-parses the JDQL
        // string at call time. This avoids reimplementing the SET-Expr emitter at compile time.
        try {
            io.vidocq.jakartaee.mansart.data.core.JdqlAst.Stmt runtimeStmt =
                    io.vidocq.jakartaee.mansart.data.core.JdqlAst.parse(jdql, attributeNames, entitySimpleName);
            if (runtimeStmt.kind() == io.vidocq.jakartaee.mansart.data.core.JdqlAst.Stmt.Kind.UPDATE
                    && hasComplexSet(runtimeStmt)) {
                return emitRuntimeFallback(jdql, method, metamodel, returnType);
            }
        } catch (io.vidocq.jakartaee.mansart.data.core.JdqlAst.ParseException refused) {
            // One grammar: what the run time refuses is refused here, whatever the local parser would make of it.
            throw new ParseException(refused.getMessage());
        }

        Lexer lex = new Lexer(jdql);
        Stmt stmt = new Parser(lex, attributeNames, entitySimpleName).parseStmt();

        return switch (stmt.kind) {
            case SELECT, COUNT -> emitSelect(stmt, method, metamodel, nameToIdx, returnType,
                    trailingPageRequest, isCursoredPageReturn);
            case AGGREGATE     -> emitAggregate(stmt, method, metamodel, nameToIdx, returnType);
            case PROJECT       -> projectedRecord(returnType) != null
                    ? emitProjectMulti(asMulti(stmt), method, metamodel, nameToIdx, returnType)
                    : emitProject(stmt, method, metamodel, nameToIdx, returnType);
            case PROJECT_MULTI -> emitProjectMulti(stmt, method, metamodel, nameToIdx, returnType);
            case UPDATE        -> emitUpdate(stmt, method, metamodel, nameToIdx, returnType);
            case DELETE        -> emitDelete(stmt, method, metamodel, nameToIdx, returnType);
        };
    }

    private static String emitAggregate(Stmt stmt, ExecutableElement method, String metamodel,
                                        Map<String, Integer> nameToIdx, TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; ");

        List<ArgRef> argsInOrder = new ArrayList<>();
        if (stmt.where != null) collectArgs(stmt.where, argsInOrder);
        sb.append(ARGS_VAR);
        for (int i = 0; i < argsInOrder.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resolveArg(argsInOrder.get(i), nameToIdx, method));
        }
        sb.append("}; ");

        String boxed = boxedReturnType(returnType);
        boolean isPrimitive = returnType.getKind().isPrimitive();
        sb.append(boxed).append(" _v = runtime.aggregate(").append(metamodel).append(".$MODEL, \"")
          .append(stmt.aggregateOp).append("\", ").append(attrRef(metamodel, stmt.scalarAttr))
          .append(", ").append(boxed).append(".class, _w, _xs); ");
        if (isPrimitive) {
            // Primitive returns can't carry null — substitute a zero of the right type when SUM/MAX
            // returns no rows.
            sb.append("return _v == null ? ").append(zeroLiteralFor(returnType)).append(" : _v;");
        } else {
            sb.append("return _v;");
        }
        return sb.toString();
    }

    private static String emitProject(Stmt stmt, ExecutableElement method, String metamodel,
                                      Map<String, Integer> nameToIdx, TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; io.vidocq.jakartaee.mansart.data.dialect.OrderBy _ob = ");
        emitOrderBy(sb, stmt.orderBy, metamodel, method);
        sb.append("; ");

        List<ArgRef> argsInOrder = new ArrayList<>();
        if (stmt.where != null) collectArgs(stmt.where, argsInOrder);
        sb.append(ARGS_VAR);
        for (int i = 0; i < argsInOrder.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resolveArg(argsInOrder.get(i), nameToIdx, method));
        }
        sb.append("}; ");

        String rt = returnType.toString();
        if (rt.startsWith("java.util.List")
                || rt.startsWith("java.util.Collection")
                || rt.startsWith("java.lang.Iterable")) {
            String elem = projectionElementBoxed(rt);
            sb.append("return runtime.projectColumn(").append(metamodel).append(MODEL_ARG)
              .append(attrRef(metamodel, stmt.scalarAttr))
              .append(", ").append(elem).append(".class, _w, _ob, _xs);");
        } else if (rt.startsWith("java.util.stream.Stream")) {
            String elem = projectionElementBoxed(rt);
            sb.append("return runtime.projectColumn(").append(metamodel).append(MODEL_ARG)
              .append(attrRef(metamodel, stmt.scalarAttr))
              .append(", ").append(elem).append(".class, _w, _ob, _xs).stream();");
        } else if (rt.startsWith("java.util.Optional")) {
            String elem = projectionElementBoxed(rt);
            sb.append(PROJECTED_LIST).append(metamodel).append(MODEL_ARG)
              .append(attrRef(metamodel, stmt.scalarAttr))
              .append(", ").append(elem).append(CLASS_WHERE_ARGS);
            sb.append("return _list.isEmpty() ? java.util.Optional.empty() : java.util.Optional.ofNullable(_list.get(0));");
        } else if (returnType instanceof javax.lang.model.type.ArrayType array) {
            // An array, of a primitive or not (MANSART-015): the column as its boxed type, copied element by element.
            String component = array.getComponentType().toString();
            sb.append(PROJECTED_LIST).append(metamodel).append(MODEL_ARG)
              .append(attrRef(metamodel, stmt.scalarAttr))
              .append(", ").append(boxedReturnType(array.getComponentType())).append(CLASS_WHERE_ARGS);
            sb.append(component).append("[] _a = new ").append(component).append("[_list.size()]; ")
              .append("for (int _i = 0; _i < _a.length; _i++) _a[_i] = _list.get(_i); return _a;");
        } else {
            // Single scalar return — fetch first, throw if absent
            String boxed = boxedReturnType(returnType);
            sb.append(PROJECTED_LIST).append(metamodel).append(MODEL_ARG)
              .append(attrRef(metamodel, stmt.scalarAttr))
              .append(", ").append(boxed).append(CLASS_WHERE_ARGS);
            sb.append("if (_list.isEmpty()) throw new jakarta.data.exceptions.EmptyResultException("
                    + "\"Projection returned no result\"); return _list.get(0);");
        }
        return sb.toString();
    }

    /**
     * M8-2 — emit a multi-column projection. Builds the {@code List<Attribute>} from the JDQL
     * SELECT list, calls {@code runtime.projectColumns}, and dispatches via the shared
     * {@code JdqlExecutor.dispatchMultiProjection(rt, elem, rows, attrs)} helper.
     */
    private static String emitProjectMulti(Stmt stmt, ExecutableElement method, String metamodel,
                                           Map<String, Integer> nameToIdx, TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; io.vidocq.jakartaee.mansart.data.dialect.OrderBy _ob = ");
        emitOrderBy(sb, stmt.orderBy, metamodel, method);
        sb.append("; ");

        sb.append("java.util.List<io.vidocq.jakartaee.mansart.data.dialect.Attribute<?, ?>> _attrs = java.util.List.of(");
        for (int i = 0; i < stmt.projectAttrs.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(attrRef(metamodel, stmt.projectAttrs.get(i)));
        }
        sb.append("); ");

        List<ArgRef> argsInOrder = new ArrayList<>();
        if (stmt.where != null) collectArgs(stmt.where, argsInOrder);
        sb.append(ARGS_VAR);
        for (int i = 0; i < argsInOrder.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resolveArg(argsInOrder.get(i), nameToIdx, method));
        }
        sb.append("}; ");

        sb.append("var _rows = runtime.projectColumns(").append(metamodel).append(".$MODEL, _attrs, _w, _ob, _xs); ");
        String rt = returnType.toString();
        String elem = projectionElementMulti(rt);
        sb.append("return (").append(rawType(rt)).append(") ")
          .append("io.vidocq.jakartaee.mansart.data.core.JdqlExecutor.dispatchMultiProjection(")
          .append(rawType(rt)).append(".class, ").append(elem).append(".class, _rows, _attrs");
        TypeElement record = projectedRecord(returnType);
        if (record != null) {
            if (record.getRecordComponents().size() != stmt.projectAttrs.size()) {
                throw new ParseException("Record " + record.getSimpleName() + " has "
                        + record.getRecordComponents().size() + " components but the SELECT lists "
                        + stmt.projectAttrs.size() + " attributes");
            }
            sb.append(", ").append(recordFactory(record));
        }
        sb.append(");");
        return sb.toString();
    }

    /** A one-attribute projection into a record goes the multi-column way, with that one attribute (MANSART-039). */
    private static Stmt asMulti(Stmt stmt) {
        stmt.projectAttrs = new ArrayList<>(List.of(stmt.scalarAttr));
        stmt.kind = Stmt.Kind.PROJECT_MULTI;
        return stmt;
    }

    /**
     * The record a projection returns — as is, in a collection, a stream, an {@code Optional} or an array — or
     * {@code null} when it returns something else.
     */
    private static TypeElement projectedRecord(TypeMirror returnType) {
        TypeMirror element = returnType;
        if (returnType instanceof javax.lang.model.type.ArrayType array) {
            element = array.getComponentType();
        } else if (returnType instanceof javax.lang.model.type.DeclaredType declared
                && !declared.getTypeArguments().isEmpty()) {
            element = declared.getTypeArguments().get(0);
        }
        if (element instanceof javax.lang.model.type.DeclaredType declared
                && declared.asElement().getKind() == javax.lang.model.element.ElementKind.RECORD) {
            return (TypeElement) declared.asElement();
        }
        return null;
    }

    /**
     * MANSART-038 — the code that builds {@code record} from a projected row, compiled in the application's module:
     * Mansart's module then needs no reflective access to the record (no {@code opens}, no {@code exports}).
     */
    private static String recordFactory(TypeElement record) {
        StringBuilder sb = new StringBuilder("_r -> new ").append(record.getQualifiedName()).append('(');
        List<? extends javax.lang.model.element.RecordComponentElement> components = record.getRecordComponents();
        for (int i = 0; i < components.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('(').append(castType(components.get(i).asType())).append(") _r[").append(i)
              .append(']');
        }
        return sb.append(')').toString();
    }

    /**
     * The type a row value is cast to before it reaches the record's constructor: boxed for a primitive (unboxed again
     * by the call), raw for a parameterised type, so the generated code compiles without an unchecked warning.
     */
    private static String castType(TypeMirror type) {
        if (type instanceof javax.lang.model.type.DeclaredType declared && !declared.getTypeArguments().isEmpty()) {
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        }
        return boxedReturnType(type);
    }

    /** M8-2 — extract the parameterised element type for multi-projection. Defaults to Object[]. */
    private static String projectionElementMulti(String rt) {
        if (rt.startsWith("java.util.Optional<") || rt.startsWith("java.util.List<")
         || rt.startsWith("java.util.Collection<") || rt.startsWith("java.lang.Iterable<")
         || rt.startsWith("java.util.stream.Stream<")) {
            int lt = rt.indexOf('<');
            int gt = rt.lastIndexOf('>');
            String inner = rt.substring(lt + 1, gt).trim();
            if (inner.startsWith(EXTENDS_WILDCARD)) inner = inner.substring(EXTENDS_WILDCARD.length());
            if (inner.startsWith(SUPER_WILDCARD))   inner = inner.substring(SUPER_WILDCARD.length());
            return inner.equals(OBJECT_ARRAY) ? OBJECT_ARRAY : inner;
        }
        if (rt.endsWith("[][]")) return OBJECT_ARRAY;
        if (rt.endsWith("[]"))   return rt.substring(0, rt.length() - 2);
        return rt;
    }

    private static String rawType(String rt) {
        int lt = rt.indexOf('<');
        return lt < 0 ? rt : rt.substring(0, lt);
    }

    private static String projectionElementBoxed(String genericRt) {
        int lt = genericRt.indexOf('<');
        int gt = genericRt.lastIndexOf('>');
        if (lt < 0 || gt < 0) return "java.lang.Object";
        String inner = genericRt.substring(lt + 1, gt).trim();
        // Strip wildcard markers and bounds for simple reflection-friendly extraction
        if (inner.startsWith(EXTENDS_WILDCARD)) inner = inner.substring(EXTENDS_WILDCARD.length());
        if (inner.startsWith(SUPER_WILDCARD))   inner = inner.substring(SUPER_WILDCARD.length());
        return inner;
    }

    private static String boxedReturnType(TypeMirror t) {
        return switch (t.toString()) {
            case "boolean" -> "java.lang.Boolean";
            case "byte"    -> "java.lang.Byte";
            case "short"   -> "java.lang.Short";
            case "int"     -> "java.lang.Integer";
            case "long"    -> "java.lang.Long";
            case "float"   -> "java.lang.Float";
            case "double"  -> "java.lang.Double";
            case "char"    -> "java.lang.Character";
            default        -> t.toString();
        };
    }

    private static String zeroLiteralFor(TypeMirror t) {
        return switch (t.toString()) {
            case "long"   -> "0L";
            case "double" -> "0.0";
            case "float"  -> "0.0f";
            default       -> "0";
        };
    }

    private static String emitSelect(Stmt stmt, ExecutableElement method, String metamodel,
                                     Map<String, Integer> nameToIdx, TypeMirror returnType,
                                     boolean trailingPageRequest, boolean isCursoredPageReturn) {
        StringBuilder sb = new StringBuilder();
        // For IN with a collection arg, the Where AST and args must be built at runtime.
        boolean hasInList = stmt.where != null && containsInList(stmt.where);

        if (hasInList) {
            return emitDynamicInBody(stmt, method, metamodel, nameToIdx, returnType,
                    trailingPageRequest, isCursoredPageReturn);
        }

        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; ");

        sb.append("io.vidocq.jakartaee.mansart.data.dialect.OrderBy _ob = ");
        emitOrderBy(sb, stmt.orderBy, metamodel, method);
        sb.append("; ");

        List<ArgRef> argsInOrder = new ArrayList<>();
        if (stmt.where != null) collectArgs(stmt.where, argsInOrder);

        sb.append(ARGS_VAR);
        for (int i = 0; i < argsInOrder.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resolveArg(argsInOrder.get(i), nameToIdx, method));
        }
        sb.append("}; ");

        if (stmt.kind == Stmt.Kind.COUNT) {
            sb.append(RETURN_COUNT_WHERE).append(metamodel).append(MODEL_WHERE_ARGS);
        } else {
            sb.append(dispatch(returnType, metamodel, trailingPageRequest, isCursoredPageReturn, method));
        }
        return sb.toString();
    }

    private static String emitUpdate(Stmt stmt, ExecutableElement method, String metamodel,
                                     Map<String, Integer> nameToIdx, TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        // SET column references
        sb.append("java.util.List<io.vidocq.jakartaee.mansart.data.dialect.Attribute<?, ?>> _attrs = java.util.List.of(");
        for (int i = 0; i < stmt.setAssignments.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(metamodel).append('.').append(stmt.setAssignments.get(i).attr);
        }
        sb.append("); ");

        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; ");

        // args = SET values (in order) then WHERE args (in render order)
        sb.append(ARGS_VAR);
        boolean first = true;
        for (SetAssign sa : stmt.setAssignments) {
            if (!first) sb.append(", ");
            sb.append(resolveArg(sa.arg, nameToIdx, method));
            first = false;
        }
        if (stmt.where != null) {
            List<ArgRef> whereArgs = new ArrayList<>();
            collectArgs(stmt.where, whereArgs);
            for (ArgRef a : whereArgs) {
                if (!first) sb.append(", ");
                sb.append(resolveArg(a, nameToIdx, method));
                first = false;
            }
        }
        sb.append("}; ");

        String call = "runtime.executeUpdate(" + metamodel + ".$MODEL, _attrs, _w, _xs)";
        return sb.append(returnFromVoidLongInt(call, returnType)).toString();
    }

    private static String emitDelete(Stmt stmt, ExecutableElement method, String metamodel,
                                     Map<String, Integer> nameToIdx, TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        sb.append(WHERE_VAR);
        emitPredicate(sb, stmt.where, metamodel);
        sb.append("; ");

        List<ArgRef> argsInOrder = new ArrayList<>();
        if (stmt.where != null) collectArgs(stmt.where, argsInOrder);

        sb.append(ARGS_VAR);
        for (int i = 0; i < argsInOrder.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resolveArg(argsInOrder.get(i), nameToIdx, method));
        }
        sb.append("}; ");

        String call = "runtime.deleteWhere(" + metamodel + ".$MODEL, _w, _xs)";
        return sb.append(returnFromVoidLongInt(call, returnType)).toString();
    }

    private static String returnFromVoidLongInt(String call, TypeMirror returnType) {
        return switch (returnType.getKind()) {
            case VOID -> call + ";";
            case INT  -> "return (int) " + call + ";";
            default   -> "return " + call + ";";
        };
    }

    /**
     * Generates a body that builds {@code Where} + args dynamically when any {@code IN} takes a
     * {@code Collection}. Predeclares one {@code _colN} per In(collection); the Where is built as
     * a single nested expression, with empty-In substituted by {@link io.vidocq.jakartaee.mansart.data.dialect.Where#ALWAYS_FALSE}.
     */
    private static String emitDynamicInBody(Stmt stmt, ExecutableElement method, String metamodel,
                                            Map<String, Integer> nameToIdx, TypeMirror returnType,
                                            boolean trailingPageRequest, boolean isCursoredPageReturn) {
        StringBuilder sb = new StringBuilder();
        DynCtx ctx = new DynCtx();

        // 1) Pre-declare one local Collection variable per In(collection) node.
        declareInCollections(sb, stmt.where, nameToIdx, method, ctx);

        // 2) Build args at runtime in the Where AST traversal order. Emit an empty list first.
        sb.append("java.util.List<java.lang.Object> _args = new java.util.ArrayList<>(); ");

        // 3) Build the Where as a single Java expression; emitArgs side-effect appends to _args.
        sb.append(WHERE_VAR);
        sb.append(buildWhereExpr(stmt.where, metamodel, nameToIdx, method, ctx));
        sb.append("; ");

        // 4) Append args in the order the AST traversal will render bind sites.
        emitArgs(sb, stmt.where, nameToIdx, method, ctx);

        sb.append("Object[] _xs = _args.toArray(); ");

        sb.append("io.vidocq.jakartaee.mansart.data.dialect.OrderBy _ob = ");
        emitOrderBy(sb, stmt.orderBy, metamodel, method);
        sb.append("; ");

        if (stmt.kind == Stmt.Kind.COUNT) {
            sb.append(RETURN_COUNT_WHERE).append(metamodel).append(MODEL_WHERE_ARGS);
            return sb.toString();
        }
        sb.append(dispatch(returnType, metamodel, trailingPageRequest, isCursoredPageReturn, method));
        return sb.toString();
    }

    private static final class DynCtx {
        final java.util.IdentityHashMap<Object, String> colVar = new java.util.IdentityHashMap<>();
        int counter = 0;
    }

    private static void declareInCollections(StringBuilder sb, Pred p,
                                             Map<String, Integer> nameToIdx, ExecutableElement m,
                                             DynCtx ctx) {
        if (p == null) return;
        switch (p) {
            case In in when in.collection() -> declareCollection(sb, in, in.args().get(0), nameToIdx, m, ctx);
            case FnIn in when in.collection() -> declareCollection(sb, in, in.args().get(0), nameToIdx, m, ctx);
            case And(var children) -> { for (Pred c : children) declareInCollections(sb, c, nameToIdx, m, ctx); }
            case Or(var children) -> { for (Pred c : children) declareInCollections(sb, c, nameToIdx, m, ctx); }
            case Not(var child) -> declareInCollections(sb, child, nameToIdx, m, ctx);
            default    -> { /* no IN collection to declare */ }
        }
    }

    /** {@code java.util.Collection<?> _colN = (java.util.Collection<?>) <arg>;}, the variable recorded for {@code in}. */
    private static void declareCollection(StringBuilder sb, Pred in, ArgRef arg,
                                          Map<String, Integer> nameToIdx, ExecutableElement m, DynCtx ctx) {
        String name = "_col" + ctx.counter++;
        ctx.colVar.put(in, name);
        sb.append("java.util.Collection<?> ").append(name)
          .append(" = (java.util.Collection<?>) ").append(resolveArg(arg, nameToIdx, m)).append("; ");
    }

    private static String buildWhereExpr(Pred p, String metamodel,
                                         Map<String, Integer> nameToIdx, ExecutableElement m,
                                         DynCtx ctx) {
        String pkg = "io.vidocq.jakartaee.mansart.data.dialect.Where";
        if (p == null) return pkg + ".ALWAYS_TRUE";
        return switch (p) {
            case Cmp c        -> cmpExpr(pkg, metamodel, c.op, c.attr);
            case FnCmp c      -> wrapFunc(pkg, c.fn, cmpExpr(pkg, metamodel, c.op, c.attr));
            case IsNull(var attr, var negated)     -> isNullExpr(pkg, metamodel, negated, attr);
            case FnIsNull(var fn, var attr, var negated)   -> wrapFunc(pkg, fn, isNullExpr(pkg, metamodel, negated, attr));
            case Between b    -> betweenExpr(pkg, metamodel, b.attr);
            case FnBetween b  -> wrapFunc(pkg, b.fn, betweenExpr(pkg, metamodel, b.attr));
            case In in        -> inExpr(pkg, metamodel, in, ctx);
            case FnIn in      -> wrapFunc(pkg, in.fn, fnInExpr(pkg, metamodel, in, ctx));
            case And(var children) -> pkg + ".and(" + children.stream()
                    .map(c -> buildWhereExpr(c, metamodel, nameToIdx, m, ctx))
                    .reduce((x, y) -> x + ", " + y).orElse("") + ")";
            case Or(var children) -> pkg + ".or("  + children.stream()
                    .map(c -> buildWhereExpr(c, metamodel, nameToIdx, m, ctx))
                    .reduce((x, y) -> x + ", " + y).orElse("") + ")";
            case Not(var child) -> "new " + pkg + ".Not(" + buildWhereExpr(child, metamodel, nameToIdx, m, ctx) + ")";
        };
    }

    private static String cmpExpr(String pkg, String metamodel, Op op, String attr) {
        String cls = switch (op) {
            case EQ -> "Eq"; case NE -> "NotEq";
            case LT -> "Lt"; case LTE -> "Lte";
            case GT -> "Gt"; case GTE -> "Gte";
            case LIKE -> "Like";
        };
        return "new " + pkg + "." + cls + "(" + attrRef(metamodel, attr) + ")";
    }

    private static String isNullExpr(String pkg, String metamodel, boolean neg, String attr) {
        return "new " + pkg + "." + (neg ? "IsNotNull" : "IsNull") + "(" + attrRef(metamodel, attr) + ")";
    }

    private static String betweenExpr(String pkg, String metamodel, String attr) {
        return "new " + pkg + ".Between(" + attrRef(metamodel, attr) + ")";
    }

    private static String inExpr(String pkg, String metamodel, In in, DynCtx ctx) {
        if (in.collection) {
            String col = ctx.colVar.get(in);
            return col + ".isEmpty() ? " + pkg + ".ALWAYS_FALSE : new " + pkg + ".In("
                    + attrRef(metamodel, in.attr) + ", " + col + ".size())";
        }
        return "new " + pkg + ".In(" + attrRef(metamodel, in.attr) + ", " + in.args.size() + ")";
    }

    private static String fnInExpr(String pkg, String metamodel, FnIn in, DynCtx ctx) {
        if (in.collection) {
            String col = ctx.colVar.get(in);
            return col + ".isEmpty() ? " + pkg + ".ALWAYS_FALSE : new " + pkg + ".In("
                    + attrRef(metamodel, in.attr) + ", " + col + ".size())";
        }
        return "new " + pkg + ".In(" + attrRef(metamodel, in.attr) + ", " + in.args.size() + ")";
    }

    private static String wrapFunc(String pkg, String fn, String inner) {
        return "new " + pkg + FUNC_OPEN + fn + "\", " + inner + ")";
    }

    /**
     * M8-3 — emit an Attribute reference. Flat names map to {@code metamodel.attr} (compile-time
     * static field), dotted paths route through {@code PathResolver.resolve(model, "a.b.c")}
     * which returns a {@code JoinedAttribute} for the dialect to interpret as joined column.
     */
    private static String attrRef(String metamodel, String attr) {
        if (attr.indexOf('.') < 0) return metamodel + "." + attr;
        return "io.vidocq.jakartaee.mansart.data.core.PathResolver.resolve(" + metamodel + ".$MODEL, \"" + attr + "\")";
    }

    /** M8-1f — at least one SET assignment whose RHS is not a plain ArgRef (i.e. arithmetic or
     *  scalar function call). The runtime fallback handles those without compile-time emit code. */
    private static boolean hasComplexSet(io.vidocq.jakartaee.mansart.data.core.JdqlAst.Stmt stmt) {
        for (var sa : stmt.setAssignments()) {
            if (!(sa.value() instanceof io.vidocq.jakartaee.mansart.data.core.JdqlAst.ExprArg)) return true;
        }
        return false;
    }

    /**
     * M8-1f — emit a method body that defers JDQL execution to the runtime. The generated code
     * forwards the raw JDQL string and the call-site arguments; {@code JdqlExecutor.executeJdql}
     * re-parses, builds the model, and dispatches the statement.
     */
    private static String emitRuntimeFallback(String jdql, ExecutableElement method, String metamodel,
                                              TypeMirror returnType) {
        StringBuilder sb = new StringBuilder();
        sb.append("Object[] _xs = new java.lang.Object[]{");
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("arg").append(i);
        }
        sb.append("}; ");
        // Resolved once, when the holder class initializes, not on every call.
        sb.append("final class _CallSite { static final java.lang.reflect.Method M = ")
          .append(repoCallSite(method)).append("; } ");
        sb.append("java.lang.reflect.Method _m = _CallSite.M; ");
        sb.append("Object _r = io.vidocq.jakartaee.mansart.data.core.JdqlExecutor.executeJdql(")
          .append(quote(jdql)).append(", _m, ").append(metamodel).append(".$MODEL, runtime, _xs); ");
        return sb.append(returnFromRuntimeFallback(returnType)).toString();
    }

    /** The repository method, found on the interface that declares it, as {@code JdqlExecutor.callSite} finds it. */
    private static String repoCallSite(ExecutableElement method) {
        StringBuilder sb = new StringBuilder("io.vidocq.jakartaee.mansart.data.core.JdqlExecutor.callSite(")
                .append(((javax.lang.model.element.TypeElement) method.getEnclosingElement()).getQualifiedName())
                .append(".class, \"").append(method.getSimpleName()).append("\"");
        for (var p : method.getParameters()) {
            sb.append(", ").append(p.asType().toString()).append(".class");
        }
        return sb.append(")").toString();
    }

    private static String returnFromRuntimeFallback(TypeMirror returnType) {
        return switch (returnType.getKind()) {
            case VOID    -> "";
            case INT     -> "return ((Number) _r).intValue();";
            case LONG    -> "return ((Number) _r).longValue();";
            case BOOLEAN -> "return (Boolean) _r;";
            default      -> "return (" + returnType + ") _r;";
        };
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"'  -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default   -> sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static void emitArgs(StringBuilder sb, Pred p,
                                 Map<String, Integer> nameToIdx, ExecutableElement m, DynCtx ctx) {
        if (p == null) return;
        switch (p) {
            case Cmp(_, _, var arg)       -> emitArg(sb, arg, nameToIdx, m);
            case FnCmp(_, _, _, var arg)  -> emitArg(sb, arg, nameToIdx, m);
            case IsNull _, FnIsNull _     -> { /* no argument */ }
            case Between(_, var lo, var hi) -> {
                emitArg(sb, lo, nameToIdx, m);
                emitArg(sb, hi, nameToIdx, m);
            }
            case FnBetween(_, _, var lo, var hi) -> {
                emitArg(sb, lo, nameToIdx, m);
                emitArg(sb, hi, nameToIdx, m);
            }
            case In in   -> emitInArgs(sb, in.collection(), in.args(), ctx.colVar.get(in), nameToIdx, m);
            case FnIn in -> emitInArgs(sb, in.collection(), in.args(), ctx.colVar.get(in), nameToIdx, m);
            case And(var children) -> { for (Pred c : children) emitArgs(sb, c, nameToIdx, m, ctx); }
            case Or(var children)  -> { for (Pred c : children) emitArgs(sb, c, nameToIdx, m, ctx); }
            case Not(var child)    -> emitArgs(sb, child, nameToIdx, m, ctx);
        }
    }

    private static void emitArg(StringBuilder sb, ArgRef arg, Map<String, Integer> nameToIdx, ExecutableElement m) {
        sb.append("_args.add(").append(resolveArg(arg, nameToIdx, m)).append("); ");
    }

    /** The values of an IN: each element of the collection variable, or each listed argument. */
    private static void emitInArgs(StringBuilder sb, boolean collection, List<ArgRef> args, String colVar,
                                   Map<String, Integer> nameToIdx, ExecutableElement m) {
        if (collection) {
            sb.append("for (Object _v : ").append(colVar).append(") _args.add(_v); ");
        } else {
            for (ArgRef a : args) emitArg(sb, a, nameToIdx, m);
        }
    }

    private static boolean containsInList(Pred p) {
        return switch (p) {
            case In in       -> in.collection;
            case FnIn in     -> in.collection;
            case And(var children)       -> children.stream().anyMatch(JdqlParser::containsInList);
            case Or(var children)        -> children.stream().anyMatch(JdqlParser::containsInList);
            case Not(var child)       -> containsInList(child);
            default          -> false;
        };
    }

    /**
     * The name a query refers to {@code parameter} by: the value of its {@code @jakarta.data.repository.Param}, else
     * its Java name, which needs {@code -parameters} on a class file (mansart#41).
     */
    static String queryParameterName(javax.lang.model.element.VariableElement parameter) {
        for (var mirror : parameter.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().toString().equals("jakarta.data.repository.Param")) {
                for (var entry : mirror.getElementValues().entrySet()) {
                    if (entry.getKey().getSimpleName().contentEquals("value")) {
                        return String.valueOf(entry.getValue().getValue());
                    }
                }
            }
        }
        return parameter.getSimpleName().toString();
    }

    private static String resolveArg(ArgRef ref, Map<String, Integer> nameToIdx, ExecutableElement m) {
        int idx;
        if (ref.named != null) {
            Integer mapped = nameToIdx.get(ref.named);
            if (mapped == null) {
                throw new ParseException("@Query references :" + ref.named
                        + " but method " + m.getSimpleName() + " has no parameter with that name. "
                        + "Name it with @Param, compile with `-parameters` so APT can see the names, or use ?N.");
            }
            idx = mapped;
        } else {
            idx = ref.positional - 1;
            if (idx >= m.getParameters().size()) {
                throw new ParseException("?" + ref.positional + " names no parameter of the method "
                        + m.getSimpleName());
            }
        }
        return "arg" + idx;
    }

    private static String dispatch(TypeMirror returnType, String metamodel,
                                   boolean trailingPageRequest, boolean isCursoredPageReturn,
                                   ExecutableElement m) {
        String rt = returnType.toString();
        if (trailingPageRequest) {
            String runtimeMethod = isCursoredPageReturn ? "queryCursored" : "queryPage";
            int lastIdx = m.getParameters().size() - 1;
            return "return runtime." + runtimeMethod + "(" + metamodel + ".$MODEL, _w, _ob, arg"
                    + lastIdx + ", _xs);";
        }
        if (rt.startsWith("java.util.Optional")) {
            return "return runtime.queryOne(" + metamodel + MODEL_WHERE_ARGS;
        }
        if (rt.startsWith("java.util.stream.Stream")) {
            return "return runtime.queryList(" + metamodel + ".$MODEL, _w, _ob, _xs).stream();";
        }
        if (rt.startsWith("java.util.List")
                || rt.startsWith("java.util.Collection")
                || rt.startsWith("java.lang.Iterable")) {
            return "return runtime.queryList(" + metamodel + ".$MODEL, _w, _ob, _xs);";
        }
        if (rt.equals("long")) {
            return RETURN_COUNT_WHERE + metamodel + MODEL_WHERE_ARGS;
        }
        if (rt.equals("boolean")) {
            return "return runtime.existsWhere(" + metamodel + MODEL_WHERE_ARGS;
        }
        // Single-entity return → fetch one, throw if absent.
        return "return runtime.queryOne(" + metamodel + ".$MODEL, _w, _xs).orElseThrow("
                + "() -> new jakarta.data.exceptions.EmptyResultException(\"@Query returned no result\"));";
    }

    /* ---------- AST ---------- */

    static final class Stmt {
        enum Kind { SELECT, COUNT, UPDATE, DELETE, AGGREGATE, PROJECT, PROJECT_MULTI }
        Kind kind = Kind.SELECT;
        Pred where;
        List<Order> orderBy = new ArrayList<>();
        List<SetAssign> setAssignments = new ArrayList<>();
        String aggregateOp;       // "SUM" | "AVG" | "MIN" | "MAX" when kind == AGGREGATE
        String scalarAttr;        // attribute name for AGGREGATE / PROJECT
        /** M8-2 — for {@link Kind#PROJECT_MULTI}: list of attribute names selected. */
        List<String> projectAttrs = new ArrayList<>();
    }
    /** M8-1f — value can be a plain ArgRef (simple form) or a complex Expr (scalar fn / arithmetic).
     *  When complex, the emitter routes the UPDATE through {@code JdqlExecutor.executeJdql} which
     *  re-parses the JDQL at runtime and shares the AST walker with the runtime path. */
    record SetAssign(String attr, ArgRef arg, boolean complex) {
        SetAssign(String attr, ArgRef arg) { this(attr, arg, false); }
        static SetAssign complex(String attr) { return new SetAssign(attr, null, true); }
    }
    sealed interface Pred permits Cmp, FnCmp, IsNull, FnIsNull, Between, FnBetween,
                                  In, FnIn, And, Or, Not {}
    record Cmp(String attr, Op op, ArgRef arg)              implements Pred {}
    /** M8-1 — comparator with a unary scalar function on the LHS: {@code UPPER(attr) op ?}. */
    record FnCmp(String fn, String attr, Op op, ArgRef arg)  implements Pred {}
    record IsNull(String attr, boolean negated)             implements Pred {}
    /** M8-1 — {@code fn(attr) IS [NOT] NULL}. */
    record FnIsNull(String fn, String attr, boolean negated) implements Pred {}
    record Between(String attr, ArgRef lo, ArgRef hi)       implements Pred {}
    /** M8-1 — {@code fn(attr) BETWEEN ? AND ?}. */
    record FnBetween(String fn, String attr, ArgRef lo, ArgRef hi) implements Pred {}
    /** {@code attr IN :collectionParam} (single ArgRef whose value is a Collection)
     *  OR {@code attr IN (:p1, :p2, ?N …)} (multiple ArgRefs, each a scalar). */
    record In(String attr, List<ArgRef> args, boolean collection) implements Pred {}
    /** M8-1 — {@code fn(attr) IN (...)}. */
    record FnIn(String fn, String attr, List<ArgRef> args, boolean collection) implements Pred {}
    record And(List<Pred> children)                         implements Pred {}
    record Or(List<Pred> children)                          implements Pred {}
    record Not(Pred child)                                  implements Pred {}
    record Order(String attr, boolean asc) {}
    /** A {@code :name} or {@code ?N} reference inside the JDQL. */
    static final class ArgRef {
        String named;
        int positional;
        ArgRef(String n) { named = n; }
        ArgRef(int p) { positional = p; }
    }
    enum Op { EQ, NE, LT, LTE, GT, GTE, LIKE }

    /* ---------- code emission ---------- */

    private static void emitPredicate(StringBuilder sb, Pred p, String metamodel) {
        String pkg = "io.vidocq.jakartaee.mansart.data.dialect.Where";
        if (p == null) { sb.append(pkg).append(".ALWAYS_TRUE"); return; }
        switch (p) {
            case Cmp c -> emitCmpExpr(sb, pkg, metamodel, c.op, c.attr);
            case FnCmp c -> {
                sb.append("new ").append(pkg).append(FUNC_OPEN).append(c.fn).append("\", ");
                emitCmpExpr(sb, pkg, metamodel, c.op, c.attr);
                sb.append(')');
            }
            case IsNull(var attr, var negated) -> emitIsNullExpr(sb, pkg, metamodel, negated, attr);
            case FnIsNull(var fn, var attr, var negated) -> {
                sb.append("new ").append(pkg).append(FUNC_OPEN).append(fn).append("\", ");
                emitIsNullExpr(sb, pkg, metamodel, negated, attr);
                sb.append(')');
            }
            case Between b -> emitBetweenExpr(sb, pkg, metamodel, b.attr);
            case FnBetween b -> {
                sb.append("new ").append(pkg).append(FUNC_OPEN).append(b.fn).append("\", ");
                emitBetweenExpr(sb, pkg, metamodel, b.attr);
                sb.append(')');
            }
            case In(var attr, var args, var collection) -> {
                if (collection) throw new IllegalStateException("Collection-IN must go through the dynamic path");
                emitInExpr(sb, pkg, metamodel, attr, args.size());
            }
            case FnIn(var fn, var attr, var args, var collection) -> {
                if (collection) throw new IllegalStateException("Collection-IN must go through the dynamic path");
                sb.append("new ").append(pkg).append(FUNC_OPEN).append(fn).append("\", ");
                emitInExpr(sb, pkg, metamodel, attr, args.size());
                sb.append(')');
            }
            case And(var children) -> emitCombinator(sb, "and", children, metamodel);
            case Or(var children) -> emitCombinator(sb, "or",  children, metamodel);
            case Not(var child) -> {
                sb.append("new ").append(pkg).append(".Not(");
                emitPredicate(sb, child, metamodel);
                sb.append(')');
            }
        }
    }

    private static void emitCmpExpr(StringBuilder sb, String pkg, String metamodel, Op op, String attr) {
        String cls = switch (op) {
            case EQ -> "Eq"; case NE -> "NotEq";
            case LT -> "Lt"; case LTE -> "Lte";
            case GT -> "Gt"; case GTE -> "Gte";
            case LIKE -> "Like";
        };
        sb.append("new ").append(pkg).append('.').append(cls).append('(')
          .append(attrRef(metamodel, attr)).append(')');
    }

    private static void emitIsNullExpr(StringBuilder sb, String pkg, String metamodel, boolean neg, String attr) {
        sb.append("new ").append(pkg).append('.').append(neg ? "IsNotNull" : "IsNull")
          .append('(').append(attrRef(metamodel, attr)).append(')');
    }

    private static void emitBetweenExpr(StringBuilder sb, String pkg, String metamodel, String attr) {
        sb.append("new ").append(pkg).append(".Between(")
          .append(attrRef(metamodel, attr)).append(')');
    }

    private static void emitInExpr(StringBuilder sb, String pkg, String metamodel, String attr, int n) {
        sb.append("new ").append(pkg).append(".In(")
          .append(attrRef(metamodel, attr)).append(", ").append(n).append(')');
    }

    private static void emitCombinator(StringBuilder sb, String op, List<Pred> children, String metamodel) {
        sb.append("io.vidocq.jakartaee.mansart.data.dialect.Where.").append(op).append('(');
        for (int i = 0; i < children.size(); i++) {
            if (i > 0) sb.append(", ");
            emitPredicate(sb, children.get(i), metamodel);
        }
        sb.append(')');
    }

    /**
     * The order of the statement, followed by the {@code Sort}, {@code Sort[]} and {@code Order} arguments of
     * {@code method} (BUG-20261224-56).
     */
    private static void emitOrderBy(StringBuilder sb, List<Order> orders, String metamodel, ExecutableElement method) {
        var staticOrder = new StringBuilder();
        emitStaticOrderBy(staticOrder, orders, metamodel);
        var parameterTypes = new ArrayList<TypeMirror>();
        for (var p : method.getParameters()) parameterTypes.add(p.asType());
        sb.append(withDynamicSorts(staticOrder.toString(), metamodel, parameterTypes));
    }

    /**
     * Wraps the static order {@code orderBy} of a generated query so that the {@code Sort}, {@code Sort[]} and
     * {@code Order} parameters among {@code parameterTypes} are applied after it, and checked against the entity's
     * attributes, by {@code RepositoryRuntime.orderBy}; {@code orderBy} as is when there is none.
     */
    static String withDynamicSorts(String orderBy, String metamodel, List<? extends TypeMirror> parameterTypes) {
        var sorts = new ArrayList<String>();
        for (int i = 0; i < parameterTypes.size(); i++) {
            if (isSortOrOrder(parameterTypes.get(i))) sorts.add("arg" + i);
        }
        if (sorts.isEmpty()) return orderBy;
        return "runtime.orderBy(" + metamodel + ".$MODEL, " + orderBy + ", new java.lang.Object[]{"
                + String.join(", ", sorts) + "})";
    }

    private static boolean isSortOrOrder(TypeMirror type) {
        TypeMirror t = type instanceof javax.lang.model.type.ArrayType array ? array.getComponentType() : type;
        if (!(t instanceof javax.lang.model.type.DeclaredType declared)) return false;
        String name = ((TypeElement) declared.asElement()).getQualifiedName().toString();
        return name.equals("jakarta.data.Sort") || name.equals("jakarta.data.Order");
    }

    private static void emitStaticOrderBy(StringBuilder sb, List<Order> orders, String metamodel) {
        if (orders.isEmpty()) { sb.append("io.vidocq.jakartaee.mansart.data.dialect.OrderBy.NONE"); return; }
        sb.append("new io.vidocq.jakartaee.mansart.data.dialect.OrderBy(java.util.List.of(");
        for (int i = 0; i < orders.size(); i++) {
            if (i > 0) sb.append(", ");
            Order o = orders.get(i);
            sb.append("io.vidocq.jakartaee.mansart.data.dialect.OrderBy.Order.")
              .append(o.asc ? "asc" : "desc")
              .append('(').append(attrRef(metamodel, o.attr)).append(')');
        }
        sb.append("))");
    }

    private static void collectArgs(Pred p, List<ArgRef> out) {
        switch (p) {
            case Cmp c        -> out.add(c.arg);
            case FnCmp c      -> out.add(c.arg);
            case Between b    -> { out.add(b.lo); out.add(b.hi); }
            case FnBetween b  -> { out.add(b.lo); out.add(b.hi); }
            case IsNull _   -> { /* no argument */ }
            case FnIsNull _ -> { /* no argument */ }
            case In in        -> out.addAll(in.args);   // works for non-collection literal IN
            case FnIn in      -> out.addAll(in.args);
            case And(var children)        -> { for (Pred c : children) collectArgs(c, out); }
            case Or(var children)        -> { for (Pred c : children) collectArgs(c, out); }
            case Not(var child)        -> collectArgs(child, out);
        }
    }

    /* ---------- lexer ---------- */

    private enum Tk { IDENT, KW, EQ, NE, LT, LTE, GT, GTE, LPAREN, RPAREN, COMMA, NAMED, POS, STAR, EOF }
    private record Token(Tk kind, String text) {}

    private static final class Lexer {
        private final String src;
        private int pos = 0;
        private Token lookahead;
        Lexer(String src) { this.src = src; }

        Token peek() {
            if (lookahead == null) lookahead = scan();
            return lookahead;
        }
        Token consume() {
            Token t = peek();
            lookahead = null;
            return t;
        }
        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) pos++;
        }
        private Token scan() {
            skipWs();
            if (pos >= src.length()) return new Token(Tk.EOF, "");
            char c = src.charAt(pos);
            return switch (c) {
                case '(' -> consume(Tk.LPAREN, "(");
                case ')' -> consume(Tk.RPAREN, ")");
                case ',' -> consume(Tk.COMMA, ",");
                case '*' -> consume(Tk.STAR, "*");
                case '=' -> consume(Tk.EQ, "=");
                case '<', '>', '!' -> comparison(c);
                case ':' -> parameter(Tk.NAMED, ch -> Character.isLetterOrDigit(ch) || ch == '_',
                        "Empty named parameter ':'");
                case '?' -> parameter(Tk.POS, Character::isDigit,
                        "Positional parameter '?' must be followed by digits");
                default -> word(c);
            };
        }

        /** {@code <}, {@code <=}, {@code <>}, {@code >}, {@code >=} or {@code !=}. */
        private Token comparison(char c) {
            pos++;
            String pair = pos < src.length() ? "" + c + src.charAt(pos) : "";
            return switch (pair) {
                case "<=" -> consume(Tk.LTE, pair);
                case "<>", "!=" -> consume(Tk.NE, pair);
                case ">=" -> consume(Tk.GTE, pair);
                default -> lone(c);
            };
        }

        /** {@code <} or {@code >} alone; a {@code !} alone is not an operator. */
        private static Token lone(char c) {
            if (c == '!') throw new ParseException("Unexpected '!'");
            return c == '<' ? new Token(Tk.LT, "<") : new Token(Tk.GT, ">");
        }

        /** The token of {@code kind} spelled {@code text}, whose last character is at the position: read past it. */
        private Token consume(Tk kind, String text) {
            pos++;
            return new Token(kind, text);
        }

        /** A {@code :name} or {@code ?N} parameter: the characters after the sigil that {@code part} accepts. */
        private Token parameter(Tk kind, java.util.function.IntPredicate part, String whenEmpty) {
            pos++;
            int start = pos;
            while (pos < src.length() && part.test(src.charAt(pos))) pos++;
            if (start == pos) throw new ParseException(whenEmpty);
            return new Token(kind, src.substring(start, pos));
        }

        /** A keyword or an identifier — M8-3: a dotted path (book.author.name) is one identifier. */
        private Token word(char c) {
            if (!Character.isLetter(c) && c != '_') {
                throw new ParseException("Unexpected character '" + c + "' at position " + pos);
            }
            int start = pos;
            while (pos < src.length() && (Character.isLetterOrDigit(src.charAt(pos))
                    || src.charAt(pos) == '_' || src.charAt(pos) == '.'))
                pos++;
            String w = src.substring(start, pos);
            // Keywords are matched on the *full* token but only when they don't contain
            // a dot — a dotted token is necessarily an attribute path.
            if (isKeyword(w) && w.indexOf('.') < 0) return new Token(Tk.KW, w.toUpperCase(Locale.ROOT));
            return new Token(Tk.IDENT, w);
        }
        private static boolean isKeyword(String w) {
            // M8-1 — scalar function names (UPPER/LOWER/LENGTH/ABS/CONCAT) are NOT registered
            // as keywords here — they would shadow homonym attribute names (e.g. TCK Box.length).
            // The parser detects them contextually as IDENT followed by '('.
            return switch (w.toUpperCase(Locale.ROOT)) {
                case "FROM", WHERE, "ORDER", "BY", "AND", "OR", "NOT",
                     "IS", "NULL", BETWEEN, "LIKE", "ASC", "DESC",
                     "SELECT", "UPDATE", "DELETE", "SET", "IN", "COUNT", "THIS",
                     "SUM", "AVG", "MIN", "MAX" -> true;
                default -> false;
            };
        }
    }

    /* ---------- parser ---------- */

    private static final class Parser {
        private final Lexer lex;
        private final Set<String> attrNames;
        private final String entityName;

        Parser(Lexer lex, Set<String> attrNames, String entityName) {
            this.lex = lex; this.attrNames = attrNames; this.entityName = entityName;
        }

        Stmt parseStmt() {
            // Optional SELECT clause: SELECT this | SELECT COUNT(*) | SELECT COUNT(this)
            Stmt s = new Stmt();
            if (peekKw("SELECT")) {
                lex.consume();
                parseSelected(s);
            }
            if (peekKw("UPDATE")) return parseUpdate(s);
            if (peekKw("DELETE")) return parseDelete(s);
            // JDQL leaves FROM out when the repository has a primary entity: the query targets it (mansart#41).
            if (peekKw("FROM")) {
                lex.consume();
                expectEntity("@Query FROM ");
            }
            parseWhere(s);
            if (peekKw("ORDER")) {
                lex.consume(); expectKw("BY");
                s.orderBy.add(parseOrder());
                while (lex.peek().kind == Tk.COMMA) { lex.consume(); s.orderBy.add(parseOrder()); }
            }
            expectEof();
            return s;
        }

        /** What a SELECT clause selects: {@code COUNT(*)}, {@code this}, an aggregate or attributes. */
        private void parseSelected(Stmt s) {
            if (peekKw("COUNT")) {
                lex.consume();
                expect(Tk.LPAREN, "Expected '(' after COUNT");
                Token inside = lex.consume();
                boolean ok = inside.kind == Tk.STAR
                        || (inside.kind == Tk.KW && inside.text.equals("THIS"));
                if (!ok) throw new ParseException("Expected COUNT(*) or COUNT(this), got: " + inside.text);
                expect(Tk.RPAREN, "Expected ')' after COUNT(...)");
                s.kind = Stmt.Kind.COUNT;
            } else if (peekKw("THIS")) {
                lex.consume();
                // SELECT this — same as default
            } else if (peekAggregate()) {
                Token agg = lex.consume();
                expect(Tk.LPAREN, "Expected '(' after " + agg.text);
                String attr = expectAttr();
                expect(Tk.RPAREN, "Expected ')' after " + agg.text + "(...)");
                s.kind = Stmt.Kind.AGGREGATE;
                s.aggregateOp = agg.text;
                s.scalarAttr = attr;
            } else if (lex.peek().kind == Tk.IDENT) {
                parseProjected(s);
            } else {
                throw new ParseException("Unexpected token after SELECT: " + lex.peek().text);
            }
        }

        /** M8-2 — SELECT a [, b, c, …] : single attr → PROJECT, multi → PROJECT_MULTI. */
        private void parseProjected(Stmt s) {
            String first = expectAttr();
            if (lex.peek().kind != Tk.COMMA) {
                s.kind = Stmt.Kind.PROJECT;
                s.scalarAttr = first;
                return;
            }
            s.kind = Stmt.Kind.PROJECT_MULTI;
            s.projectAttrs.add(first);
            while (lex.peek().kind == Tk.COMMA) {
                lex.consume();
                s.projectAttrs.add(expectAttr());
            }
        }

        private Stmt parseUpdate(Stmt s) {
            lex.consume();
            expectEntity("@Query UPDATE ");
            expectKw("SET");
            s.kind = Stmt.Kind.UPDATE;
            s.setAssignments.add(parseSetAssign());
            while (lex.peek().kind == Tk.COMMA) { lex.consume(); s.setAssignments.add(parseSetAssign()); }
            parseWhere(s);
            expectEof();
            return s;
        }

        private Stmt parseDelete(Stmt s) {
            lex.consume();
            expectKw("FROM");
            expectEntity("@Query DELETE FROM ");
            s.kind = Stmt.Kind.DELETE;
            parseWhere(s);
            expectEof();
            return s;
        }

        /** The entity name after {@code clause}, which must be the repository's. */
        private void expectEntity(String clause) {
            String named = expectIdent();
            if (!named.equals(entityName)) {
                throw new ParseException(clause + named + " does not match repository entity " + entityName);
            }
        }

        private void parseWhere(Stmt s) {
            if (peekKw(WHERE)) { lex.consume(); s.where = parseExpr(); }
        }

        /** Consumes the next token, which must be of {@code kind}. */
        private void expect(Tk kind, String message) {
            if (lex.peek().kind != kind) throw new ParseException(message);
            lex.consume();
        }

        SetAssign parseSetAssign() {
            String attr = expectAttr();
            if (lex.peek().kind != Tk.EQ) throw new ParseException("Expected '=' in SET clause");
            lex.consume();
            return new SetAssign(attr, parseArg());
        }

        private void expectEof() {
            if (lex.peek().kind != Tk.EOF) {
                throw new ParseException("Trailing tokens after end of @Query: " + lex.peek().text);
            }
        }

        Order parseOrder() {
            String attr = expectAttr();
            boolean asc = true;
            if (peekKw("ASC")) { lex.consume(); }
            else if (peekKw("DESC")) { lex.consume(); asc = false; }
            return new Order(attr, asc);
        }

        Pred parseExpr() { return parseOr(); }

        Pred parseOr() {
            Pred left = parseAnd();
            while (peekKw("OR")) {
                lex.consume();
                Pred right = parseAnd();
                if (left instanceof Or(var children)) {
                    List<Pred> all = new ArrayList<>(children); all.add(right); left = new Or(all);
                } else { left = new Or(List.of(left, right)); }
            }
            return left;
        }

        Pred parseAnd() {
            Pred left = parseUnary();
            while (peekKw("AND")) {
                lex.consume();
                Pred right = parseUnary();
                if (left instanceof And(var children)) {
                    List<Pred> all = new ArrayList<>(children); all.add(right); left = new And(all);
                } else { left = new And(List.of(left, right)); }
            }
            return left;
        }

        Pred parseUnary() {
            if (peekKw("NOT")) { lex.consume(); return new Not(parseUnary()); }
            return parsePrimary();
        }

        Pred parsePrimary() {
            if (lex.peek().kind == Tk.LPAREN) {
                lex.consume();
                Pred p = parseExpr();
                if (lex.peek().kind != Tk.RPAREN) throw new ParseException("Expected ')'");
                lex.consume();
                return p;
            }
            // M8-1 — LHS may be a unary scalar function on an attribute: UPPER(name) = ?, …
            // Detected contextually (IDENT immediately followed by '(') so that attribute
            // names like Box.length are not shadowed by the LENGTH function name.
            if (lex.peek().kind == Tk.IDENT && isUnaryFn(lex.peek().text.toUpperCase(Locale.ROOT))) {
                return parseFunctionOrAttribute(lex.consume());
            }
            String attr = expectAttr();
            return parseRhs(attr);
        }

        /** After an identifier named like a unary function: {@code fn(attr) …}, or the attribute of that name. */
        private Pred parseFunctionOrAttribute(Token name) {
            String upper = name.text.toUpperCase(Locale.ROOT);
            if (lex.peek().kind == Tk.LPAREN) {
                lex.consume();
                String attr = expectAttr();
                expect(Tk.RPAREN, "Expected ')' after " + upper + "(attr)");
                return parseFnRhs(upper, attr);
            }
            if (!attrNames.contains(name.text)) {
                throw new ParseException("Unknown attribute '" + name.text + "' on entity " + entityName);
            }
            return parseRhs(name.text);
        }

        private Pred parseRhs(String attr) {
            if (peekKw("IS")) {
                lex.consume();
                boolean negated = false;
                if (peekKw("NOT")) { lex.consume(); negated = true; }
                expectKw("NULL");
                return new IsNull(attr, negated);
            }
            if (peekKw(BETWEEN)) {
                lex.consume();
                ArgRef lo = parseArg();
                expectKw("AND");
                ArgRef hi = parseArg();
                return new Between(attr, lo, hi);
            }
            if (peekKw("LIKE")) {
                lex.consume();
                return new Cmp(attr, Op.LIKE, parseArg());
            }
            if (peekKw("IN")) {
                lex.consume();
                if (lex.peek().kind == Tk.LPAREN) {
                    lex.consume();
                    List<ArgRef> elems = new ArrayList<>();
                    elems.add(parseArg());
                    while (lex.peek().kind == Tk.COMMA) { lex.consume(); elems.add(parseArg()); }
                    if (lex.peek().kind != Tk.RPAREN) throw new ParseException("Expected ')' to close IN(...)");
                    lex.consume();
                    return new In(attr, elems, false);
                }
                return new In(attr, List.of(parseArg()), true);
            }
            Op op = expectCmpOp(attr);
            return new Cmp(attr, op, parseArg());
        }

        /** M8-1 — RHS parser for {@code fn(attr) ...}. Mirrors {@link #parseRhs} but emits Fn* preds. */
        private Pred parseFnRhs(String fn, String attr) {
            if (peekKw("IS")) {
                lex.consume();
                boolean negated = false;
                if (peekKw("NOT")) { lex.consume(); negated = true; }
                expectKw("NULL");
                return new FnIsNull(fn, attr, negated);
            }
            if (peekKw(BETWEEN)) {
                lex.consume();
                ArgRef lo = parseArg();
                expectKw("AND");
                ArgRef hi = parseArg();
                return new FnBetween(fn, attr, lo, hi);
            }
            if (peekKw("LIKE")) {
                lex.consume();
                return new FnCmp(fn, attr, Op.LIKE, parseArg());
            }
            if (peekKw("IN")) {
                lex.consume();
                if (lex.peek().kind == Tk.LPAREN) {
                    lex.consume();
                    List<ArgRef> elems = new ArrayList<>();
                    elems.add(parseArg());
                    while (lex.peek().kind == Tk.COMMA) { lex.consume(); elems.add(parseArg()); }
                    if (lex.peek().kind != Tk.RPAREN) throw new ParseException("Expected ')' to close IN(...)");
                    lex.consume();
                    return new FnIn(fn, attr, elems, false);
                }
                return new FnIn(fn, attr, List.of(parseArg()), true);
            }
            Op op = expectCmpOp(fn + "(" + attr + ")");
            return new FnCmp(fn, attr, op, parseArg());
        }

        private Op expectCmpOp(String label) {
            Op op = switch (lex.peek().kind) {
                case EQ  -> Op.EQ;
                case NE  -> Op.NE;
                case LT  -> Op.LT;
                case LTE -> Op.LTE;
                case GT  -> Op.GT;
                case GTE -> Op.GTE;
                default  -> throw new ParseException(
                        "Expected comparison operator after '" + label + "', got: " + lex.peek().text);
            };
            lex.consume();
            return op;
        }

        private static boolean isUnaryFn(String kw) {
            return switch (kw) { case "UPPER", "LOWER", "LENGTH", "ABS" -> true; default -> false; };
        }

        ArgRef parseArg() {
            Token t = lex.consume();
            return switch (t.kind) {
                case NAMED -> new ArgRef(t.text);
                case POS   -> new ArgRef(Integer.parseInt(t.text));
                default    -> throw new ParseException("Expected :name or ?N, got: " + t.text);
            };
        }

        private String expectAttr() {
            Token t = lex.consume();
            if (t.kind != Tk.IDENT) throw new ParseException("Expected attribute name, got: " + t.text);
            // M8-3 — accept dotted paths (book.author.name). Validate only the head; downstream
            // resolution in JdqlExecutor walks the chain via target metamodels.
            int dot = t.text.indexOf('.');
            String head = dot < 0 ? t.text : t.text.substring(0, dot);
            if (!attrNames.contains(head)) {
                throw new ParseException("Unknown attribute '" + head + "' on entity " + entityName);
            }
            return t.text;
        }
        private String expectIdent() {
            Token t = lex.consume();
            if (t.kind != Tk.IDENT) throw new ParseException("Expected identifier, got: " + t.text);
            return t.text;
        }
        private void expectKw(String kw) {
            Token t = lex.consume();
            if (t.kind != Tk.KW || !t.text.equals(kw)) {
                throw new ParseException("Expected " + kw + ", got: " + t.text);
            }
        }
        private boolean peekKw(String kw) {
            Token t = lex.peek();
            return t.kind == Tk.KW && t.text.equals(kw);
        }
        private boolean peekAggregate() {
            Token t = lex.peek();
            if (t.kind != Tk.KW) return false;
            return switch (t.text) { case "SUM", "AVG", "MIN", "MAX" -> true; default -> false; };
        }
    }

    static final class ParseException extends RuntimeException {
        ParseException(String message) { super(message); }
    }
}
