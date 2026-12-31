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
package io.vidocq.jakartaee.peano.core.internal;

import java.util.Objects;
import java.util.Map;
import java.lang.reflect.Method;
import java.util.function.Supplier;
import jakarta.el.ELContext;
import jakarta.el.PropertyNotWritableException;
import jakarta.el.ValueExpression;
import jakarta.el.ValueReference;
import io.vidocq.jakartaee.peano.core.internal.evaluation.AccessorCatalog;
import io.vidocq.jakartaee.peano.core.internal.evaluation.Bindings;
import io.vidocq.jakartaee.peano.core.internal.evaluation.GeneratedAccessorELResolver;
import io.vidocq.jakartaee.peano.core.internal.evaluation.Interpreter;
import io.vidocq.jakartaee.peano.core.internal.evaluation.ResolverAccess;
import io.vidocq.jakartaee.peano.core.internal.syntax.Ast;
import io.vidocq.jakartaee.peano.core.internal.syntax.Template;

/** Value expression with immutable parse-time bindings and context-owned resolution. */
// java:S1948 - the parse tree, the function table and the wrapped object are not Serializable, and this class never
// writes them: writeReplace hands a serialization proxy (ExpressionSerialization) to the stream and readObject refuses
// anything else (ExpressionSerializationTest).
@SuppressWarnings("java:S1948")
final class PeanoValueExpression extends ValueExpression {
    private static final long serialVersionUID = 1L;
    private static final String CONTEXT = "context";
    private final Class<?> expectedType;
    private final String source;
    private final Template template;
    private final Template identity;
    private final Object instance;
    private final boolean objectExpression;
    private final Map<String, ValueExpression> variables;
    private final Map<String, Method> functions;
    /** The creating factory's accessor catalog; absent after deserialization (EL-019). */
    private final transient Supplier<AccessorCatalog> accessors;

    /** A parsed expression: template, identity and creation-time bindings. */
    private PeanoValueExpression(Class<?> expectedType, String source, ExpressionAnalysis analysis,
            Map<String, ValueExpression> variables, Map<String, Method> functions, Supplier<AccessorCatalog> accessors) {
        this.expectedType = expectedType;
        this.source = source;
        this.template = analysis.template();
        this.identity = analysis.identity();
        this.instance = null;
        this.objectExpression = false;
        this.variables = variables;
        this.functions = functions;
        this.accessors = accessors;
    }

    /** An object wrapped by ExpressionFactory.createValueExpression(Object, Class). */
    private PeanoValueExpression(Object instance, Class<?> expectedType) {
        this.expectedType = expectedType;
        this.source = null;
        this.template = null;
        this.identity = null;
        this.instance = instance;
        this.objectExpression = true;
        this.variables = Map.of();
        this.functions = Map.of();
        this.accessors = null;
    }

    static PeanoValueExpression text(String source, Class<?> expectedType, ELContext context) {
        return text(source, expectedType, context, ExpressionAnalysis.parse(source));
    }

    static PeanoValueExpression text(String source, Class<?> expectedType, ELContext context, ExpressionAnalysis analysis) {
        return text(source, expectedType, context, analysis, null);
    }

    static PeanoValueExpression text(String source, Class<?> expectedType, ELContext context, ExpressionAnalysis analysis,
            Supplier<AccessorCatalog> accessors) {
        return new PeanoValueExpression(expectedType, source, analysis,
                Bindings.capture(analysis, context), Bindings.captureFunctions(analysis, context), accessors);
    }

    static PeanoValueExpression object(Object instance, Class<?> expectedType) {
        return new PeanoValueExpression(instance, expectedType);
    }

    // The signature of jakarta.el.ValueExpression#getValue, which the Jakarta EL API imposes.
    @Override
    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    public <T> T getValue(ELContext context) {
        Objects.requireNonNull(context, CONTEXT);
        if (!objectExpression) context.notifyBeforeEvaluation(source);
        T value = (T) context.convertToType(rawValue(context), expectedType);
        if (!objectExpression) context.notifyAfterEvaluation(source);
        return value;
    }

    @Override
    public void setValue(ELContext context, Object value) {
        Objects.requireNonNull(context, CONTEXT);
        Ast body = body();
        if (lambdaArgument(body, context)) {
            throw new PropertyNotWritableException("Lambda arguments are read-only");
        }
        ValueExpression variable = variable(body);
        if (variable != null) {
            variable.setValue(context, value);
            return;
        }
        ResolverAccess.Location location = location(body, context);
        if (location == null) throw new PropertyNotWritableException("This expression is read-only");
        ResolverAccess.write(context, location, value);
    }

    @Override
    public boolean isReadOnly(ELContext context) {
        Objects.requireNonNull(context, CONTEXT);
        Ast body = body();
        if (lambdaArgument(body, context)) return true;
        ValueExpression variable = variable(body);
        if (variable != null) return variable.isReadOnly(context);
        ResolverAccess.Location location = location(body, context);
        return location == null || ResolverAccess.readOnly(context, location);
    }

    @Override
    public Class<?> getType(ELContext context) {
        Objects.requireNonNull(context, CONTEXT);
        Ast body = body();
        if (!lambdaArgument(body, context)) {
            ValueExpression variable = variable(body);
            if (variable != null) return variable.getType(context);
            ResolverAccess.Location location = location(body, context);
            if (location != null) return ResolverAccess.type(context, location);
        }
        if (!objectExpression && body == null) return String.class;
        Object value = rawValue(context);
        return value == null ? null : value.getClass();
    }

    @Override
    public ValueReference getValueReference(ELContext context) {
        Objects.requireNonNull(context, CONTEXT);
        Ast body = body();
        if (lambdaArgument(body, context)) return null;
        ValueExpression variable = variable(body);
        if (variable != null) return variable.getValueReference(context);
        ResolverAccess.Location location = location(body, context);
        return location == null ? null : ResolverAccess.reference(context, location);
    }

    private Object rawValue(ELContext context) {
        if (objectExpression) return instance;
        prepare(context);
        return Interpreter.evaluate(template, context, variables, functions);
    }

    /** Only function calls reach the tables outside the resolver chain. */
    private void prepare(ELContext context) {
        if (!functions.isEmpty()) GeneratedAccessorELResolver.prepare(context, accessors);
    }

    private Object writeReplace() {
        return ExpressionSerialization.create(false, objectExpression, source, instance,
                expectedType, null, variables, functions);
    }

    private void readObject(java.io.ObjectInputStream input) throws java.io.InvalidObjectException {
        throw new java.io.InvalidObjectException("Serialization proxy required");
    }

    private Ast body() {
        if (objectExpression || template.parts().size() != 1) return null;
        return template.parts().getFirst() instanceof Template.Evaluation(Ast evaluated) ? evaluated : null;
    }

    private boolean lambdaArgument(Ast body, ELContext context) {
        return body instanceof Ast.Identifier(String name) && context.isLambdaArgument(name);
    }

    private ValueExpression variable(Ast body) {
        return body instanceof Ast.Identifier(String name) ? variables.get(name) : null;
    }

    private ResolverAccess.Location location(Ast body, ELContext context) {
        if (body instanceof Ast.Identifier(String name)) return new ResolverAccess.Location(null, name);
        prepare(context);
        if (body instanceof Ast.Property property) return ResolverAccess.property(property, context, variables, functions);
        return null;
    }

    @Override
    public Class<?> getExpectedType() {
        return expectedType;
    }

    @Override
    public String getExpressionString() {
        return objectExpression ? String.valueOf(instance) : source;
    }

    @Override
    public boolean isLiteralText() {
        return objectExpression || template.kind() == Template.Kind.LITERAL;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PeanoValueExpression expression
                && expectedType == expression.expectedType
                && objectExpression == expression.objectExpression
                && variables.equals(expression.variables)
                && functions.equals(expression.functions)
                && (objectExpression ? Objects.equals(instance, expression.instance)
                        : identity.equals(expression.identity));
    }

    @Override
    public int hashCode() {
        return Objects.hash(expectedType, objectExpression, objectExpression ? instance : identity, variables, functions);
    }
}

