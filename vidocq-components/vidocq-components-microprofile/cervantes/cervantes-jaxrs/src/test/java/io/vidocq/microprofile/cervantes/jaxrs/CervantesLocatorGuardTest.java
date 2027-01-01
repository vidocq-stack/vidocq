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

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.SecurityContext;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * vidocq-security-scans#344 (F201): a class-level {@code @RolesAllowed} on a root resource, and the security annotations
 * of a sub-resource locator, are enforced before the locator runs, with the answers of the method filter.
 */
class CervantesLocatorGuardTest {

    @RolesAllowed("admin")
    static class AdminRoot {
        public Object sub() { return null; }
        @PermitAll public Object open() { return null; }
        @DenyAll public Object closed() { return null; }
    }

    static class OpenRoot {
        public Object sub() { return null; }
        @RolesAllowed("auditor") public Object audited() { return null; }
    }

    /** A locator declared on an interface with {@code @PermitAll}, run on a class that asks for a role. */
    interface OpenApi {
        @PermitAll Object sub();
    }

    @RolesAllowed("admin")
    static class SecuredImpl implements OpenApi {
        @Override public Object sub() { return null; }
    }

    /** A locator declared on a superclass with {@code @PermitAll}, overridden in a class that asks for a role. */
    static class OpenBase {
        @PermitAll public Object sub() { return null; }
    }

    @RolesAllowed("admin")
    static class SecuredChild extends OpenBase {
        @Override public Object sub() { return null; }
    }

    /** A locator the bean inherits from a superclass, the bean asking for a role. */
    static class PlainBase {
        public Object sub() { return null; }
    }

    @RolesAllowed("admin")
    static class SecuredBean extends PlainBase { }

    /** What a CDI container hands out for {@link SecuredBean}: no annotation of its own. */
    static final class SecuredBean_ClientProxy extends SecuredBean { }

    /** The locator Cassini hands the guard is the declaration that carries the JAX-RS annotations, not the override. */
    private int refusalOfDeclaration(Class<?> declaring, Class<?> runsOn, String locator, SecurityContext caller)
            throws NoSuchMethodException {
        var method = declaring.getMethod(locator);
        return assertThrows(WebApplicationException.class, () -> guard.beforeLocator(runsOn, method, caller))
                .getResponse().getStatus();
    }

    @Test
    void theClassConstraintAppliesToALocatorDeclaredOnAnInterfaceWithPermitAll() throws Exception {
        assertEquals(401, refusalOfDeclaration(OpenApi.class, SecuredImpl.class, "sub", caller(null)));
        assertEquals(403, refusalOfDeclaration(OpenApi.class, SecuredImpl.class, "sub", caller("bob", "user")));
        var method = OpenApi.class.getMethod("sub");
        assertDoesNotThrow(() -> guard.beforeLocator(SecuredImpl.class, method, caller("alice", "admin")));
    }

    @Test
    void theClassConstraintAppliesToALocatorDeclaredOnASuperclassWithPermitAll() throws Exception {
        assertEquals(401, refusalOfDeclaration(OpenBase.class, SecuredChild.class, "sub", caller(null)));
    }

    @Test
    void theClassConstraintOfABeanAppliesThroughItsContainerGeneratedClass() throws Exception {
        assertEquals(401, refusalOfDeclaration(PlainBase.class, SecuredBean_ClientProxy.class, "sub", caller(null)));
        assertEquals(403, refusalOfDeclaration(PlainBase.class, SecuredBean_ClientProxy.class, "sub",
                caller("bob", "user")));
        var method = PlainBase.class.getMethod("sub");
        assertDoesNotThrow(() -> guard.beforeLocator(SecuredBean_ClientProxy.class, method, caller("alice", "admin")));
    }

    /** What Weld and an intercepting container hand out for {@link SecuredBean}. */
    static class SecuredBean$$_WeldClientProxy extends SecuredBean { }

    static class SecuredBean$$Intercepted extends SecuredBean { }

    /** An application class whose name ends like a client proxy, but which is not final: not a generated class. */
    static class Plain_ClientProxy extends SecuredBean { }

    @Test
    void theClassBehindAGeneratedClassIsFoundByItsName() {
        assertEquals(SecuredBean.class, CervantesLocatorGuard.classBehind(SecuredBean$$_WeldClientProxy.class));
        assertEquals(SecuredBean.class, CervantesLocatorGuard.classBehind(SecuredBean$$Intercepted.class));
        assertEquals(SecuredBean.class, CervantesLocatorGuard.classBehind(SecuredBean_ClientProxy.class));
        assertEquals(Plain_ClientProxy.class, CervantesLocatorGuard.classBehind(Plain_ClientProxy.class));
        assertEquals(SecuredBean.class, CervantesLocatorGuard.classBehind(SecuredBean.class));
    }

    interface WithDefault {
        default Object sub() { return null; }

        static Object of() { return null; }
    }

    static class KeepsDefault implements WithDefault { }

    static class Overloads {
        public Object sub(String a, String b) { return a + b; }

        public Object sub(Integer id) { return id; }
    }

    /** Methods of the same name that do not implement {@code Overloads.sub(Integer)}, met before it is. */
    static class OverloadsChild extends Overloads {
        public Object sub(String a, String b, String c) { return a + b + c; }

        public Object sub(String a) { return a; }

        public static Object sub(Long id) { return id; }
    }

    static class Generic<T> {
        public Object sub(T value) { return value; }
    }

    /** Its override stands behind a bridge method {@code sub(Object)}. */
    static class Narrowed extends Generic<String> {
        @Override public Object sub(String value) { return value; }
    }

    @Test
    void theImplementationIsSearchedPastTheMethodsThatDoNotFit() throws Exception {
        var declaration = Overloads.class.getMethod("sub", Integer.class);
        assertEquals(declaration, CervantesLocatorGuard.implementationOf(OverloadsChild.class, declaration));
        var generic = Generic.class.getMethod("sub", Object.class);
        assertEquals(Narrowed.class.getMethod("sub", String.class),
                CervantesLocatorGuard.implementationOf(Narrowed.class, generic));
        var onInterface = WithDefault.class.getMethod("sub");
        assertEquals(onInterface, CervantesLocatorGuard.implementationOf(WithDefault.class, onInterface));
        assertEquals(WithDefault.class, CervantesLocatorGuard.classBehind(WithDefault.class));
    }

    @Test
    void theImplementationOfADeclarationIsTheMethodThatRuns() throws Exception {
        var inherited = WithDefault.class.getMethod("sub");
        assertEquals(inherited, CervantesLocatorGuard.implementationOf(KeepsDefault.class, inherited),
                "a default method nothing overrides is its own implementation");
        var factory = WithDefault.class.getMethod("of");
        assertEquals(factory, CervantesLocatorGuard.implementationOf(KeepsDefault.class, factory),
                "a static method is not overridden");
        var one = Overloads.class.getMethod("sub", Integer.class);
        assertEquals(one, CervantesLocatorGuard.implementationOf(Overloads.class, one),
                "an overload of another arity or other parameter types does not implement it");
        var override = SecuredChild.class.getMethod("sub");
        assertEquals(override, CervantesLocatorGuard.implementationOf(SecuredChild.class, OpenBase.class.getMethod("sub")));
    }

    private final CervantesLocatorGuard guard = new CervantesLocatorGuard();

    private static SecurityContext caller(String name, String... roles) {
        Set<String> granted = Set.of(roles);
        return new SecurityContext() {
            @Override public Principal getUserPrincipal() { return name == null ? null : () -> name; }
            @Override public boolean isUserInRole(String role) { return granted.contains(role); }
            @Override public boolean isSecure() { return true; }
            @Override public String getAuthenticationScheme() { return name == null ? null : "Bearer"; }
        };
    }

    private int refusal(Class<?> type, String locator, SecurityContext caller) throws NoSuchMethodException {
        var method = type.getMethod(locator);
        return assertThrows(WebApplicationException.class, () -> guard.beforeLocator(type, method, caller))
                .getResponse().getStatus();
    }

    private void allowed(Class<?> type, String locator, SecurityContext caller) throws NoSuchMethodException {
        var method = type.getMethod(locator);
        assertDoesNotThrow(() -> guard.beforeLocator(type, method, caller));
    }

    @Test
    void aClassConstraintOfTheRootCoversItsLocator() throws Exception {
        assertEquals(401, refusal(AdminRoot.class, "sub", caller(null)), "no token");
        assertEquals(403, refusal(AdminRoot.class, "sub", caller("bob", "user")), "no role");
        allowed(AdminRoot.class, "sub", caller("alice", "admin"));
    }

    @Test
    void noTokenIsAskedForWithTheChallengeOfTheMethodFilter() throws Exception {
        var method = AdminRoot.class.getMethod("sub");
        SecurityContext anonymous = caller(null);
        var thrown = assertThrows(WebApplicationException.class,
                () -> guard.beforeLocator(AdminRoot.class, method, anonymous));
        assertNotNull(thrown.getResponse().getHeaderString("WWW-Authenticate"));
    }

    @Test
    void theAnnotationOfTheLocatorWins() throws Exception {
        allowed(AdminRoot.class, "open", caller(null));
        assertEquals(403, refusal(AdminRoot.class, "closed", caller("alice", "admin")));
        assertEquals(401, refusal(OpenRoot.class, "audited", caller(null)));
    }

    @Test
    void anUnannotatedLocatorOfAnUnannotatedClassIsOpen() throws Exception {
        allowed(OpenRoot.class, "sub", caller(null));
    }
}
