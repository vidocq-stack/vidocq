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
package io.vidocq.jakartaee.champollion.codegen.apt;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The static types of the entities the code of a compilation hands a JAX-RS {@code Response}: the argument of
 * {@code Response.ok(x)}, {@code Response.ok(x, type)}, {@code Response.accepted(x)} and {@code ResponseBuilder.entity(x)}
 * in any chain, and the {@code T} of a {@code new GenericEntity<T>(…)}, anonymous subclass or not. JAX-RS hands them to
 * JSON-B at run time, by the entity's class: no method signature shows them, so the method bodies are read, with the
 * compiler's tree API ({@code jdk.compiler}).
 *
 * <p>Asking the compiler for the element of a call attributes the class that holds it, and every class it nests, and
 * javac then refuses the record of that class that has an explicit canonical constructor, the compact one included
 * ({@code canonical constructor must not contain explicit constructor invocation}): it left an implicit
 * {@code super();} in the body, which the compilation of the next round reads as written (BUG-20261222-02). A type that
 * holds such a record, or extends a type of the compilation that does, is not read: the compiler is not asked
 * anything about it, and a note says that its entities keep the reflective mapping.</p>
 *
 * <p>Loaded only when that API is there: {@link #find} reports an empty result when the compiler does not expose its
 * trees (another compiler, or a wrapped processing environment).</p>
 */
final class ResponseEntities {

    static final String RESPONSE = "jakarta.ws.rs.core.Response";
    static final String RESPONSE_BUILDER = "jakarta.ws.rs.core.Response.ResponseBuilder";
    static final String GENERIC_ENTITY = "jakarta.ws.rs.core.GenericEntity";
    private static final Set<String> FACTORIES = Set.of("ok", "accepted");

    private ResponseEntities() {
    }

    /** The entity types the bodies of {@code types} give a {@code Response}; empty when the trees are unavailable. */
    static Optional<List<TypeMirror>> find(ProcessingEnvironment env, Collection<TypeElement> types) {
        Trees trees;
        try {
            trees = Trees.instance(env);
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
        List<TypeMirror> found = new ArrayList<>();
        for (TypeElement type : types) {
            // a nested type is scanned with its top level
            if (type.getEnclosingElement().getKind() == ElementKind.PACKAGE) scan(trees, env, type, found);
        }
        return Optional.of(found);
    }

    private static void scan(Trees trees, ProcessingEnvironment env, TypeElement type, List<TypeMirror> found) {
        TreePath path = trees.getPath(type);
        if (path != null) {
            boolean mayAttribute = !attributesACanonicalRecord(trees, env, type);
            new Scanner(trees, env, found, type, mayAttribute).scan(path, null);
        }
    }

    /**
     * Whether the compiler, asked for an element in {@code top}, would attribute a record with an explicit canonical
     * constructor: one declared in {@code top} or in a type it nests, or in a type of the compilation that one of them
     * extends (a class is attributed after its superclass and with its members).
     */
    private static boolean attributesACanonicalRecord(Trees trees, ProcessingEnvironment env, TypeElement top) {
        Set<TypeElement> seen = new HashSet<>();
        Deque<TypeElement> queue = new ArrayDeque<>();
        queue.add(top);
        while (!queue.isEmpty()) {
            TypeElement type = queue.poll();
            TreePath path = trees.getPath(type);
            if (path == null || !seen.add(type)) continue;   // a class file: nothing of it is attributed
            Declared declared = new Declared(trees);
            declared.scan(path, null);
            if (declared.unknownRecord) return true;
            for (TypeElement t : declared.types) {
                if (hasExplicitCanonicalConstructor(env.getElementUtils(), t)) return true;
                if (t.getSuperclass() instanceof DeclaredType d) queue.add((TypeElement) d.asElement());
            }
        }
        return false;
    }

    private static boolean hasExplicitCanonicalConstructor(Elements elements, TypeElement type) {
        return type.getKind() == ElementKind.RECORD && type.getEnclosedElements().stream()
                .anyMatch(e -> e instanceof ExecutableElement c && c.getKind() == ElementKind.CONSTRUCTOR
                        && elements.isCanonicalConstructor(c) && elements.getOrigin(c) == Elements.Origin.EXPLICIT);
    }

    /** The types a tree declares, nested ones included; a record that has no element yet (a local one) is unknown. */
    private static final class Declared extends TreePathScanner<Void, Void> {

        private final Trees trees;
        private final List<TypeElement> types = new ArrayList<>();
        private boolean unknownRecord;

        Declared(Trees trees) {
            this.trees = trees;
        }

        @Override
        public Void visitClass(ClassTree tree, Void unused) {
            if (trees.getElement(getCurrentPath()) instanceof TypeElement type) {
                types.add(type);
            } else if (tree.getKind() == Tree.Kind.RECORD) {
                unknownRecord = true;
            }
            return super.visitClass(tree, null);
        }
    }

    /** Collects the entity of each {@code Response} call and each {@code GenericEntity} creation. */
    private static final class Scanner extends TreePathScanner<Void, Void> {

        private final Trees trees;
        private final ProcessingEnvironment env;
        private final List<TypeMirror> found;
        private final TypeElement top;
        /** Whether the compiler may be asked for the element of a call: see the class comment. */
        private final boolean mayAttribute;
        private boolean noted;

        Scanner(Trees trees, ProcessingEnvironment env, List<TypeMirror> found, TypeElement top, boolean mayAttribute) {
            this.trees = trees;
            this.env = env;
            this.found = found;
            this.top = top;
            this.mayAttribute = mayAttribute;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
            if (!mayTakeEntity(call)) return super.visitMethodInvocation(call, null);
            if (!mayAttribute) {
                note();
                return super.visitMethodInvocation(call, null);
            }
            Element method = trees.getElement(getCurrentPath());
            if (method instanceof ExecutableElement m && !call.getArguments().isEmpty() && takesEntity(m)) {
                ExpressionTree argument = call.getArguments().getFirst();
                add(trees.getTypeMirror(new TreePath(getCurrentPath(), argument)));
            }
            return super.visitMethodInvocation(call, null);
        }

        /** Whether the method called is named as one that takes an entity: the compiler is asked about those only. */
        private static boolean mayTakeEntity(MethodInvocationTree call) {
            String name = switch (call.getMethodSelect()) {
                case MemberSelectTree select -> select.getIdentifier().toString();
                case IdentifierTree identifier -> identifier.getName().toString();
                default -> "";
            };
            return FACTORIES.contains(name) || "entity".equals(name);
        }

        private void note() {
            if (noted) return;
            noted = true;
            env.getMessager().printMessage(Diagnostic.Kind.NOTE, "Champollion: the method bodies of this type are not"
                    + " read for the entities given a JAX-RS Response: it holds a record with an explicit canonical"
                    + " constructor, which javac refuses once the processor has made it attribute the type"
                    + " (BUG-20261222-02); those entities keep the reflective JSON-B mapping", top);
        }

        @Override
        public Void visitNewClass(NewClassTree creation, Void unused) {
            TypeMirror created = trees.getTypeMirror(getCurrentPath());
            genericEntityArgument(created).ifPresent(found::add);
            return super.visitNewClass(creation, null);
        }

        /** {@code Response.ok/accepted(entity…)} or {@code ResponseBuilder.entity(entity…)}. */
        private static boolean takesEntity(ExecutableElement m) {
            String owner = ((TypeElement) m.getEnclosingElement()).getQualifiedName().toString();
            String name = m.getSimpleName().toString();
            boolean firstIsObject = !m.getParameters().isEmpty()
                    && "java.lang.Object".equals(m.getParameters().getFirst().asType().toString());
            return firstIsObject && ((RESPONSE.equals(owner) && FACTORIES.contains(name))
                    || (RESPONSE_BUILDER.equals(owner) && "entity".equals(name)));
        }

        /** The entity type of an argument: the {@code T} of a {@code GenericEntity<T>}, else its own static type. */
        private void add(TypeMirror type) {
            if (type == null || (type.getKind() != TypeKind.DECLARED && type.getKind() != TypeKind.ARRAY)) return;
            Optional<TypeMirror> generic = genericEntityArgument(type);
            if (generic.isPresent()) {
                if (!found.contains(generic.get())) found.add(generic.get());
            } else if (!found.contains(type)) {
                found.add(type);
            }
        }

        /** The {@code T} of a {@code GenericEntity<T>} or of an (anonymous) subclass of it. */
        private Optional<TypeMirror> genericEntityArgument(TypeMirror type) {
            for (TypeMirror t = type; t != null && t.getKind() == TypeKind.DECLARED; t = superclass(t)) {
                DeclaredType d = (DeclaredType) t;
                if (((TypeElement) d.asElement()).getQualifiedName().contentEquals(GENERIC_ENTITY)) {
                    return d.getTypeArguments().size() == 1 ? Optional.of(d.getTypeArguments().getFirst())
                            : Optional.empty();
                }
            }
            return Optional.empty();
        }

        /** The superclass of {@code t} with the type arguments {@code t} gives it, or {@code null}. */
        private TypeMirror superclass(TypeMirror t) {
            return env.getTypeUtils().directSupertypes(t).stream()
                    .filter(s -> s.getKind() == TypeKind.DECLARED
                            && ((DeclaredType) s).asElement().getKind() == ElementKind.CLASS)
                    .findFirst().orElse(null);
        }
    }
}
