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
package io.vidocq.microprofile.cervantes.jaxrs;

import io.vidocq.microprofile.cervantes.jaxrs.RolesAllowedDynamicFeature.Constraint;
import io.vidocq.microprofile.cervantes.jaxrs.RolesAllowedDynamicFeature.Kind;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The security annotations of a generic declaration apply to the method that implements it with a type argument
 * (BUG-20261211-42): the method a JAX-RS runtime hands over can be the typed implementation, {@code create(String)},
 * whose parameter types differ from the erased declaration, {@code create(Object)}. No JAX-RS runtime here: the
 * decision is read from the resource class and method alone.
 */
class RolesAllowedGenericDeclarationsTest {

    interface Repository<T> {
        @DenyAll void create(T item);
        @RolesAllowed("writer") void update(T item);
        @RolesAllowed("bulk") void createAll(T[] items);
        @RolesAllowed("lister") void replace(List<T> items);
        void touch(T item);
    }

    static class StringRepository implements Repository<String> {
        @Override public void create(String item) { /* stub: only its security annotations are read */ }
        @Override public void update(String item) { /* stub: only its security annotations are read */ }
        @Override public void createAll(String[] items) { /* stub: only its security annotations are read */ }
        @Override public void replace(List<String> items) { /* stub: only its security annotations are read */ }
        @Override public void touch(String item) { /* stub: only its security annotations are read */ }

        /** An overload, which implements nothing. */
        public void create(Integer item) { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("api")
    interface ClassSecuredRepository<T> {
        void save(T item);
    }

    static class LongRepository implements ClassSecuredRepository<Long> {
        @Override public void save(Long item) { /* stub: only its security annotations are read */ }
    }

    abstract static class Store<E> {
        @RolesAllowed("admin") public abstract void put(E entry);
    }

    static class IntegerStore extends Store<Integer> {
        @Override public void put(Integer entry) { /* stub: only its security annotations are read */ }
    }

    interface Creator<T> {
        @DenyAll void create(T item);
    }

    /** Hands its own type parameter on to the interface: the resource class binds it. */
    abstract static class Middle<X extends CharSequence> implements Creator<X> { }

    static class Leaf extends Middle<String> {
        @Override public void create(String item) { /* stub: only its security annotations are read */ }
    }

    abstract static class KeyValueStore<K, V> {
        @RolesAllowed("kv") public abstract void put(K key, V value);
        public void put(V value, Integer key) { /* stub: only its security annotations are read */ }
    }

    static class StringLongStore extends KeyValueStore<String, Long> {
        @Override public void put(String key, Long value) { /* stub: only its security annotations are read */ }
        /** The type arguments swapped: an overload. */
        public void put(Long value, String key) { /* stub: only its security annotations are read */ }
    }

    interface Single<T> { @RolesAllowed("a") void f(T item); }
    interface Pair<T> { void f(T item, int count); }

    static class SingleAndPair implements Single<String>, Pair<String> {
        @Override public void f(String item) { /* stub: only its security annotations are read */ }
        @Override public void f(String item, int count) { /* stub: only its security annotations are read */ }
        public void f(Integer item) { /* stub: only its security annotations are read */ }
    }

    interface Shape<T> { @RolesAllowed("shape") default String area(T item) { return ""; } }

    record RecordShape(int x) implements Shape<String> {
        @Override public String area(String item) { return item; }
        public String area(Integer item) { return String.valueOf(item); }
    }

    abstract static class Crud<E, I> {
        @RolesAllowed("reader") public E find(I id) { return null; }
        @RolesAllowed("writer") public void save(E entity) { /* stub: only its security annotations are read */ }
    }

    @PermitAll
    static class ItemCrud extends Crud<String, Long> {
        @Override public String find(Long id) { return null; }
        /** By name: an overload of the same arity. */
        public String find(String name) { return name; }
        @Override public void save(String entity) { /* stub: only its security annotations are read */ }
        /** Of the type of the identifier: an overload. */
        public void save(Long entity) { /* stub: only its security annotations are read */ }
    }

    abstract static class Holder<T> {
        @RolesAllowed("holder") public void put(T item) { /* stub: only its security annotations are read */ }
    }

    /** Hands a parameterized type of its own type parameter on. */
    static class ListHolder<X> extends Holder<List<X>> { }

    static class StringListHolder extends ListHolder<String> {
        @Override public void put(List<String> items) { /* stub: only its security annotations are read */ }
        public void put(Set<String> items) { /* stub: only its security annotations are read */ }
    }

    /** The method that runs is generic, inherited from a superclass; the annotated declaration is not generic. */
    abstract static class CrudBase<E> {
        public void create(E entity) { /* stub: only its security annotations are read */ }
        public void remove(E entity) { /* stub: only its security annotations are read */ }
    }

    interface SecuredApi {
        @RolesAllowed("writer") void create(String item);
        @DenyAll default void remove(Long item) { /* stub: only its security annotations are read */ }
    }

    static class ItemResource extends CrudBase<String> implements SecuredApi { }

    @RolesAllowed("api")
    interface ClassSecuredApi {
        void create(String item);
    }

    static class ClassSecuredItemResource extends CrudBase<String> implements ClassSecuredApi { }

    private static Constraint constraintOf(Class<?> resourceClass, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        return RolesAllowedDynamicFeature.effectiveConstraint(resourceClass, resourceClass.getMethod(name, parameters));
    }

    private static void assertRoles(Constraint constraint, String... roles) {
        assertEquals(Kind.ROLES_ALLOWED, constraint.kind());
        assertEquals(List.of(Set.of(roles)), constraint.roleSets());
    }

    @Test
    void denyAllOfAGenericInterfaceMethod_appliesToItsTypedImplementation() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(StringRepository.class, "create", String.class).kind());
    }

    @Test
    void rolesAllowedOfAGenericInterfaceMethod_appliesToItsTypedImplementation() throws Exception {
        assertRoles(constraintOf(StringRepository.class, "update", String.class), "writer");
    }

    @Test
    void aGenericArrayParameter_isMatched() throws Exception {
        assertRoles(constraintOf(StringRepository.class, "createAll", String[].class), "bulk");
    }

    @Test
    void aParameterizedParameter_isMatched() throws Exception {
        assertRoles(constraintOf(StringRepository.class, "replace", List.class), "lister");
    }

    @Test
    void anUnannotatedGenericDeclaration_addsNothing() throws Exception {
        assertEquals(Kind.NONE, constraintOf(StringRepository.class, "touch", String.class).kind());
    }

    /** {@code create(Integer)} does not implement {@code create(T)} with {@code T} bound to {@code String}. */
    @Test
    void anOverloadThatImplementsNothing_takesNoAnnotationOfTheGenericDeclaration() throws Exception {
        assertEquals(Kind.NONE, constraintOf(StringRepository.class, "create", Integer.class).kind());
    }

    @Test
    void classLevelRolesAllowedOfAGenericInterface_appliesToTheTypedImplementation() throws Exception {
        assertRoles(constraintOf(LongRepository.class, "save", Long.class), "api");
    }

    @Test
    void rolesAllowedOfAGenericSuperclassMethod_appliesToItsTypedOverride() throws Exception {
        assertRoles(constraintOf(IntegerStore.class, "put", Integer.class), "admin");
    }

    @Test
    void aTypeArgumentHandedOnThroughASuperclass_isFollowed() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(Leaf.class, "create", String.class).kind());
    }

    /** Each type argument goes to its own type parameter: the swapped overload implements nothing. */
    @Test
    void severalTypeParameters_areBoundOneByOne() throws Exception {
        assertRoles(constraintOf(StringLongStore.class, "put", String.class, Long.class), "kv");
        assertEquals(Kind.NONE, constraintOf(StringLongStore.class, "put", Long.class, String.class).kind());
    }

    @Test
    void twoGenericInterfaces_eachMatchOnlyTheirOwnMethod() throws Exception {
        assertRoles(constraintOf(SingleAndPair.class, "f", String.class), "a");
        assertEquals(Kind.NONE, constraintOf(SingleAndPair.class, "f", String.class, int.class).kind());
        assertEquals(Kind.NONE, constraintOf(SingleAndPair.class, "f", Integer.class).kind());
    }

    @Test
    void aRecordImplementingAGenericInterface_takesItsAnnotation() throws Exception {
        assertRoles(constraintOf(RecordShape.class, "area", String.class), "shape");
        assertEquals(Kind.NONE, constraintOf(RecordShape.class, "area", Integer.class).kind());
    }

    /** The annotations of the generic superclass apply over the class-level {@code @PermitAll}; not to overloads. */
    @Test
    void theOverridesOfAGenericSuperclass_takeItsAnnotations_andItsOverloadsDoNot() throws Exception {
        assertRoles(constraintOf(ItemCrud.class, "find", Long.class), "reader");
        assertRoles(constraintOf(ItemCrud.class, "save", String.class), "writer");
        assertEquals(Kind.PERMIT_ALL, constraintOf(ItemCrud.class, "find", String.class).kind());
        assertEquals(Kind.PERMIT_ALL, constraintOf(ItemCrud.class, "save", Long.class).kind());
    }

    @Test
    void aParameterizedTypeArgumentHandedOn_isMatchedByItsRawType() throws Exception {
        assertRoles(constraintOf(StringListHolder.class, "put", List.class), "holder");
        assertEquals(Kind.NONE, constraintOf(StringListHolder.class, "put", Set.class).kind());
    }

    /** Through the feature: the typed implementation gets the {@code @DenyAll} filter. */
    @Test
    void theFeature_refusesTheTypedImplementationOfADeniedGenericMethod() throws Exception {
        CassiniTestDoubles.CapturingFeatureContext ctx = new CassiniTestDoubles.CapturingFeatureContext();
        new RolesAllowedDynamicFeature().configure(CassiniTestDoubles.resourceInfo(
                StringRepository.class, StringRepository.class.getMethod("create", String.class)), ctx);

        assertEquals(1, ctx.registered.size());
        CassiniTestDoubles.FakeRequestContext request = new CassiniTestDoubles.FakeRequestContext();
        ((RolesAllowedRequestFilter) ctx.registered.get(0)).filter(request);
        assertEquals(403, request.abortedStatus());
    }

    /** {@code CrudBase<String>.create(Object)} runs; it implements {@code SecuredApi.create(String)} (javac's bridge). */
    @Test
    void aGenericSuperclassMethodThatImplementsANonGenericInterfaceMethod_takesItsAnnotation() throws Exception {
        assertRoles(constraintOf(ItemResource.class, "create", Object.class), "writer");
    }

    @Test
    void theClassLevelAnnotationOfThatInterface_applies() throws Exception {
        assertRoles(constraintOf(ClassSecuredItemResource.class, "create", Object.class), "api");
    }

    /** {@code remove(Long)} is no implementation of {@code remove(E)} with {@code E} bound to {@code String}. */
    @Test
    void anInterfaceMethodOfAnotherParameterType_isNotTaken() throws Exception {
        assertEquals(Kind.NONE, constraintOf(ItemResource.class, "remove", Object.class).kind());
    }
}
