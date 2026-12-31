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

import io.vidocq.microprofile.cervantes.jaxrs.CassiniTestDoubles.CapturingFeatureContext;
import io.vidocq.microprofile.cervantes.jaxrs.CassiniTestDoubles.FakeRequestContext;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.SecurityContext;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Application of {@code @RolesAllowed}/{@code @PermitAll}/{@code @DenyAll} (MicroProfile JWT 2.2 §1.1):
 * method-over-class precedence and 200/401/403 status codes.
 */
class RolesAllowedEnforcementTest {

    // --- test resources ---

    static class OpenResource {
        @RolesAllowed("admin") public void adminOnly() { /* stub: only its security annotations are read */ }
        @PermitAll public void open() { /* stub: only its security annotations are read */ }
        @DenyAll public void forbidden() { /* stub: only its security annotations are read */ }
        public void unannotated() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("user")
    static class SecuredResource {
        public void inherited() { /* stub: only its security annotations are read */ }
        @PermitAll public void openMethod() { /* stub: only its security annotations are read */ }
        @RolesAllowed("admin") public void elevated() { /* stub: only its security annotations are read */ }
    }

    /**
     * Jakarta REST 4.0 §3.6: the JAX-RS annotations of a resource method may live on the interface or superclass
     * method it implements. Cassini then hands the feature the implementation (Cassini BUG-20261204-13), and a
     * security annotation on the inherited declaration must still count.
     */
    interface SecuredApi {
        @RolesAllowed("admin") void adminOnly();
        @DenyAll void forbidden();
        @RolesAllowed("admin") void reopened();
        void implementationOnly();
    }

    static class SecuredApiResource implements SecuredApi {
        @Override public void adminOnly() { /* stub: only its security annotations are read */ }
        @Override public void forbidden() { /* stub: only its security annotations are read */ }
        @Override @PermitAll public void reopened() { /* stub: only its security annotations are read */ }
        @Override @RolesAllowed("auditor") public void implementationOnly() { /* stub: only its security annotations are read */ }
    }

    abstract static class CrudBase {
        @DenyAll public abstract void delete();
    }

    static class CrudResource extends CrudBase {
        @Override public void delete() { /* stub: only its security annotations are read */ }
    }

    /*
     * Class-level annotations (Jakarta Annotations 2.1): the one of the type that declares the method applies, an
     * interface included, and an inherited annotation never loosens a class-level one.
     */

    @RolesAllowed("api")
    interface ClassSecuredApi {
        void list();
        @PermitAll void health();
        @RolesAllowed("admin") void purge();
        @DenyAll void drop();
    }

    static class ClassSecuredApiResource implements ClassSecuredApi {
        @Override public void list() { /* stub: only its security annotations are read */ }
        @Override public void health() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void drop() { /* stub: only its security annotations are read */ }
    }

    static class OpenedClassSecuredApiResource implements ClassSecuredApi {
        @Override @PermitAll public void list() { /* stub: only its security annotations are read */ }
        @Override public void health() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void drop() { /* stub: only its security annotations are read */ }
    }

    @PermitAll
    static class PermitAllClassSecuredApiResource extends ClassSecuredApiResource { }

    /** Declares {@code list()} without implementing the interface: its subclass does. */
    static class ListingBase {
        public void list() { /* stub: only its security annotations are read */ }
    }

    static class ListingThroughSuperclass extends ListingBase implements ClassSecuredApi {
        @Override public void health() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void drop() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("staff")
    static class StaffBase {
        public void report() { /* stub: only its security annotations are read */ }
        @PermitAll public void ping() { /* stub: only its security annotations are read */ }
        @RolesAllowed("auditor") public void audit() { /* stub: only its security annotations are read */ }
        public void overridden() { /* stub: only its security annotations are read */ }
    }

    static class UnannotatedStaffSub extends StaffBase {
        @Override public void overridden() { /* stub: only its security annotations are read */ }
    }

    @PermitAll
    static class PermitAllStaffSub extends StaffBase {
        public void own() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("admin")
    static class AdminStaffSub extends StaffBase {
        public void own() { /* stub: only its security annotations are read */ }
    }

    @DenyAll
    static class DeniedBase {
        public void legacy() { /* stub: only its security annotations are read */ }
    }

    static class UnannotatedDeniedSub extends DeniedBase { }

    static class PlainBase {
        public void legacy() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("user")
    static class UserPlainSub extends PlainBase { }

    /** Declares {@code list()} and implements nothing. */
    static class ListBase {
        public void list() { /* stub: only its security annotations are read */ }
    }

    interface ListApi {
        @RolesAllowed("staff") void list();
    }

    @RolesAllowed("admin")
    static class ThroughResource extends ListBase implements ListApi { }

    @PermitAll
    static class PermitAllBase {
        public void legacy() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("user")
    static class UserPermitAllSub extends PermitAllBase { }

    interface PublicApi {
        @PermitAll void status();
        @RolesAllowed("admin") void purge();
        @DenyAll void wipe();
        void plain();
    }

    @RolesAllowed("user")
    static class UserPublicApiResource implements PublicApi {
        @Override public void status() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void wipe() { /* stub: only its security annotations are read */ }
        @Override public void plain() { /* stub: only its security annotations are read */ }
    }

    @DenyAll
    static class DeniedPublicApiResource implements PublicApi {
        @Override public void status() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void wipe() { /* stub: only its security annotations are read */ }
        @Override @RolesAllowed("ops") public void plain() { /* stub: only its security annotations are read */ }
    }

    @PermitAll
    static class PermitAllPublicApiResource implements PublicApi {
        @Override public void status() { /* stub: only its security annotations are read */ }
        @Override public void purge() { /* stub: only its security annotations are read */ }
        @Override public void wipe() { /* stub: only its security annotations are read */ }
        @Override public void plain() { /* stub: only its security annotations are read */ }
    }

    // --- helpers ---

    private static ContainerRequestFilter filterFor(Class<?> clazz, String method, Class<?>... parameters)
            throws Exception {
        CapturingFeatureContext ctx = new CapturingFeatureContext();
        new RolesAllowedDynamicFeature()
                .configure(CassiniTestDoubles.resourceInfo(clazz, clazz.getMethod(method, parameters)), ctx);
        // One filter at most: JAX-RS ignores a second registration of the same filter class.
        assertTrue(ctx.registered.size() <= 1, () -> "registered " + ctx.registered);
        return ctx.registered.isEmpty() ? null : (ContainerRequestFilter) ctx.registered.get(0);
    }

    /** Asserts that {@code method} of {@code clazz} lets a caller with {@code granted} in and refuses the others. */
    private static void assertRequires(Class<?> clazz, String method, String granted) throws Exception {
        ContainerRequestFilter filter = filterFor(clazz, method);
        assertNotNull(filter, mustNotBeOpen(clazz, method));
        assertEquals(200, statusFor(filter, user("alice", granted)));
        assertEquals(403, statusFor(filter, user("bob", "someone-else")));
        assertEquals(401, statusFor(filter, null));
    }

    /**
     * Asserts that {@code method} of {@code clazz} lets in a caller with a role of each of {@code roles}, and refuses a
     * caller with only one of them.
     */
    private static void assertRequiresEach(Class<?> clazz, String method, String... roles) throws Exception {
        ContainerRequestFilter filter = filterFor(clazz, method);
        assertNotNull(filter, mustNotBeOpen(clazz, method));
        assertEquals(200, statusFor(filter, user("alice", roles)));
        for (String role : roles) {
            assertEquals(403, statusFor(filter, user("bob", role)), "a caller with only " + role);
        }
        assertEquals(401, statusFor(filter, null));
    }

    private static String mustNotBeOpen(Class<?> clazz, String method) {
        return clazz.getSimpleName() + "." + method + " must not be open";
    }

    private static void assertDenied(Class<?> clazz, String method) throws Exception {
        ContainerRequestFilter filter = filterFor(clazz, method);
        assertNotNull(filter, mustNotBeOpen(clazz, method));
        assertEquals(403, statusFor(filter, user("alice", "admin", "user", "staff", "api", "ops", "auditor")));
    }

    private static int statusFor(ContainerRequestFilter filter, SecurityContext sc) throws Exception {
        FakeRequestContext rc = new FakeRequestContext();
        if (sc != null) rc.securityContext(sc);
        filter.filter(rc); // ContainerRequestFilter#filter declares throws IOException
        return rc.isAborted() ? rc.abortedStatus() : 200;
    }

    private static SecurityContext user(String name, String... roles) {
        return new JwtSecurityContext(CassiniTestDoubles.token(name, Set.of(roles)), false);
    }

    // --- inherited declaration (Jakarta REST §3.6) ---

    @Test
    void rolesAllowedOnTheInterfaceMethod_appliesToItsImplementation() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "adminOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("bob", "user")));
        assertEquals(401, statusFor(filter, null));
    }

    @Test
    void denyAllOnTheInterfaceMethod_appliesToItsImplementation() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "forbidden");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin")));
    }

    @Test
    void denyAllOnTheSuperclassMethod_appliesToItsOverride() throws Exception {
        ContainerRequestFilter filter = filterFor(CrudResource.class, "delete");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin")));
    }

    @Test
    void anAnnotationOnTheImplementation_prevailsOverTheInheritedOne() throws Exception {
        assertNull(filterFor(SecuredApiResource.class, "reopened"));
    }

    @Test
    void rolesAllowedOnTheImplementationOnly_applies() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "implementationOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "auditor")));
        assertEquals(403, statusFor(filter, user("bob", "admin")));
    }

    // --- class-level annotation of an interface (BUG-20261210-131) ---

    @Test
    void classLevelRolesAllowedOfTheInterface_appliesToTheMethodsItDeclares() throws Exception {
        assertRequires(ClassSecuredApiResource.class, "list", "api");
    }

    @Test
    void methodLevelAnnotationsOfTheInterface_beatItsClassLevelOne() throws Exception {
        assertNull(filterFor(ClassSecuredApiResource.class, "health"));
        assertRequires(ClassSecuredApiResource.class, "purge", "admin");
        assertDenied(ClassSecuredApiResource.class, "drop");
    }

    @Test
    void anAnnotationOnTheMethodThatRuns_beatsTheClassLevelOneOfTheInterface() throws Exception {
        assertNull(filterFor(OpenedClassSecuredApiResource.class, "list"));
    }

    @Test
    void classLevelPermitAllOfTheImplementation_doesNotLiftTheClassLevelRolesAllowedOfTheInterface() throws Exception {
        assertRequires(PermitAllClassSecuredApiResource.class, "list", "api");
    }

    @Test
    void classLevelRolesAllowedOfTheInterface_appliesToAMethodInheritedFromASuperclassThatDoesNotImplementIt()
            throws Exception {
        assertRequires(ListingThroughSuperclass.class, "list", "api");
    }

    // --- class-level annotation of the superclass that declares the method (BUG-20261210-132) ---

    @Test
    void classLevelRolesAllowedOfTheDeclaringSuperclass_appliesToAnInheritedMethod() throws Exception {
        assertRequires(UnannotatedStaffSub.class, "report", "staff");
    }

    @Test
    void classLevelDenyAllOfTheDeclaringSuperclass_appliesToAnInheritedMethod() throws Exception {
        assertDenied(UnannotatedDeniedSub.class, "legacy");
    }

    @Test
    void methodLevelAnnotationsOfTheDeclaringSuperclass_beatItsClassLevelOne() throws Exception {
        assertNull(filterFor(UnannotatedStaffSub.class, "ping"));
        assertRequires(UnannotatedStaffSub.class, "audit", "auditor");
    }

    @Test
    void classLevelPermitAllOfTheSubclass_doesNotOpenAMethodItInherits() throws Exception {
        assertRequires(PermitAllStaffSub.class, "report", "staff");
        assertNull(filterFor(PermitAllStaffSub.class, "own"));
    }

    /**
     * Jakarta Annotations asks for the class-level annotation of the class that declares the method, earlier releases
     * for the one of the resource class: the caller needs both.
     */
    @Test
    void classLevelRolesAllowedOfTheDeclaringSuperclassAndOfTheSubclass_areBothRequired() throws Exception {
        assertRequiresEach(AdminStaffSub.class, "report", "staff", "admin");
        assertRequires(AdminStaffSub.class, "own", "admin");
    }

    /**
     * The superclass declares the method and implements nothing, the subclass implements the interface: the
     * {@code @RolesAllowed} of the interface method and the class-level one of the resource class both apply.
     */
    @Test
    void rolesAllowedOfAnInterfaceMethodImplementedThroughTheSuperclass_andOfTheResourceClass_areBothRequired()
            throws Exception {
        assertRequiresEach(ThroughResource.class, "list", "staff", "admin");
    }

    /** Stricter than Jakarta Annotations, as before: the class-level annotation of the resource class still counts. */
    @Test
    void classLevelRolesAllowedOfTheSubclass_appliesToAnInheritedMethodItsSuperclassLeavesOpen() throws Exception {
        assertRequires(UserPlainSub.class, "legacy", "user");
        assertRequires(UserPermitAllSub.class, "legacy", "user");
    }

    @Test
    void anOverrideWithoutAnnotation_keepsTheClassLevelRolesAllowedOfTheSuperclassThatDeclaresIt() throws Exception {
        assertRequires(UnannotatedStaffSub.class, "overridden", "staff");
    }

    // --- an inherited method-level annotation never loosens a class-level one (BUG-20261210-133) ---

    @Test
    void inheritedPermitAll_doesNotLiftTheClassLevelRolesAllowedOfTheImplementation() throws Exception {
        assertRequires(UserPublicApiResource.class, "status", "user");
    }

    @Test
    void inheritedPermitAll_doesNotLiftTheClassLevelDenyAllOfTheImplementation() throws Exception {
        assertDenied(DeniedPublicApiResource.class, "status");
    }

    @Test
    void inheritedRolesAllowed_andTheClassLevelRolesAllowedOfTheImplementation_areBothRequired() throws Exception {
        assertRequiresEach(UserPublicApiResource.class, "purge", "admin", "user");
    }

    @Test
    void inheritedRolesAllowed_doesNotLiftTheClassLevelDenyAllOfTheImplementation() throws Exception {
        assertDenied(DeniedPublicApiResource.class, "purge");
    }

    @Test
    void inheritedDenyAll_beatsAnyClassLevelAnnotation() throws Exception {
        assertDenied(UserPublicApiResource.class, "wipe");
        assertDenied(DeniedPublicApiResource.class, "wipe");
        assertDenied(PermitAllPublicApiResource.class, "wipe");
    }

    @Test
    void inheritedAnnotations_overAClassLevelPermitAll_apply() throws Exception {
        assertNull(filterFor(PermitAllPublicApiResource.class, "status"));
        assertRequires(PermitAllPublicApiResource.class, "purge", "admin");
        assertNull(filterFor(PermitAllPublicApiResource.class, "plain"));
    }

    @Test
    void anUnannotatedInterfaceMethod_takesTheClassLevelAnnotationOfTheImplementation() throws Exception {
        assertRequires(UserPublicApiResource.class, "plain", "user");
    }

    @Test
    void anAnnotationOnTheMethodThatRuns_beatsTheClassLevelDenyAllOfItsClass() throws Exception {
        assertRequires(DeniedPublicApiResource.class, "plain", "ops");
    }

    // --- a method whose annotations cannot be applied is not left open (BUG-20261210-134, BUG-20261210-135) ---

    static class RepeatedRoles {
        @RolesAllowed({"admin", "admin"}) public void twice() { /* stub: only its security annotations are read */ }
    }

    /** A role named twice made {@code Set.of} throw, and Cassini leaves the method of a failing feature open. */
    @Test
    void aRoleNamedTwice_isRequiredOnce() throws Exception {
        assertRequires(RepeatedRoles.class, "twice", "admin");
    }

    @Test
    void aMethodWhoseAnnotationsCannotBeRead_isRefusedToEveryone() throws Exception {
        assertRefusedWhenReadingFails(new TypeNotPresentException("com.example.Missing", null));
    }

    /** {@code getDeclaredMethod} throws a {@code NoClassDefFoundError} when a parameter type of a sibling is missing. */
    @Test
    void aMethodWhoseClassesCannotBeLinked_isRefusedToEveryone() throws Exception {
        assertRefusedWhenReadingFails(new NoClassDefFoundError("com/example/Missing"));
    }

    /** An {@code AnnotationFormatError} is an {@code Error}, not a {@code LinkageError} (BUG-20261211-43). */
    @Test
    void aMethodWhoseAnnotationsAreMalformed_isRefusedToEveryone() throws Exception {
        assertRefusedWhenReadingFails(new java.lang.annotation.AnnotationFormatError("malformed annotation"));
    }

    // --- a supertype that names a class missing at run time (BUG-20261211-41) ---

    /**
     * A class between the resource class and the one that declares the method cannot list its declared methods: it
     * declares nothing the method overrides, so the route is served as the annotations say, not refused to everyone.
     */
    @Test
    void anUnlinkableIntermediateClass_doesNotRefuseTheRoute() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.UserResource.class, true);

        assertRequires(resource, "list", "user");
    }

    /** The class file of the unlinkable class still says which methods it declares, and with which annotations. */
    @Test
    void theDeclarationsOfAnUnlinkableSuperclass_stillApply() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.StaffResource.class, true);

        assertRequires(resource, "report", "staff");
        assertDenied(resource, "purge");
        assertRequires(resource, "audit", "auditor");
        assertRequires(resource, "audit", "admin");
    }

    @Test
    void aGenericDeclarationOfAnUnlinkableSuperclass_stillApplies() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.GenericResource.class, true);
        CapturingFeatureContext ctx = new CapturingFeatureContext();
        new RolesAllowedDynamicFeature()
                .configure(CassiniTestDoubles.resourceInfo(resource, resource.getMethod("create", String.class)), ctx);

        assertEquals(1, ctx.registered.size());
        assertEquals(403, statusFor((ContainerRequestFilter) ctx.registered.get(0), user("alice", "admin")));
    }

    /** Read from the class file, a generic declaration does not reach an overload its erasure cannot take. */
    @Test
    void aGenericDeclarationOfAnUnlinkableSuperclass_doesNotReachAnOverload() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.GenericResource.class, true);

        assertNull(filterFor(resource, "create", Integer.class));
    }

    /** Without its class file, what the unlinkable class declares is unknown: the route is refused. */
    @Test
    void anUnlinkableIntermediateClassWithoutItsClassFile_refusesTheRoute() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.UserResource.class, false);

        assertDenied(resource, "list");
    }

    // --- a generic signature that names a class missing at run time (BUG-20261211-46) ---

    /** A {@code Set} parameter cannot override a declaration whose erased parameter is a {@code List}. */
    @Test
    void anUnreadableGenericDeclaration_doesNotReachAnOverloadItCannotBe() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.SetFinder.class, true);

        assertNull(filterFor(resource, "find", java.util.Set.class));
    }

    /** An unreadable declaration reaches the method of its erasure, its override, and not an overload of a subtype. */
    @Test
    void anUnreadableGenericDeclaration_reachesItsOverride() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.SetFinder.class, true);
        ContainerRequestFilter filter = filterFor(resource, "findAll", java.util.Collection.class);

        assertNull(filterFor(resource, "findAll", java.util.List.class));
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("bob", "user")));
    }

    /** One generic supertype that cannot be read does not lose the type arguments of the superclass. */
    @Test
    void anUnreadableGenericInterface_keepsTheTypeArgumentsOfTheSuperclass() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.ListeningFinder.class, true);

        assertNull(filterFor(resource, "find", Integer.class));
        ContainerRequestFilter override = filterFor(resource, "find", String.class);
        assertNotNull(override);
        assertEquals(200, statusFor(override, user("alice", "admin")));
        assertEquals(403, statusFor(override, user("bob", "user")));
    }

    /** The type arguments of an interface listed with the unreadable one are unknown: its declaration still applies. */
    @Test
    void anUnreadableGenericInterface_stillLetsTheOtherInterfacesConstrain() throws Exception {
        Class<?> resource = unlinkable(UnlinkableHierarchy.ListeningFinder.class, true);
        ContainerRequestFilter filter = filterFor(resource, "name", String.class);

        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin", "user")));
    }

    /** {@code fixture}, loaded where {@code UnlinkableHierarchy.Missing} is missing. */
    private static Class<?> unlinkable(Class<?> fixture, boolean classFilesReadable) throws ClassNotFoundException {
        return UnlinkableHierarchy.load(UnlinkableHierarchy.loader(classFilesReadable), fixture);
    }

    private static void assertRefusedWhenReadingFails(Throwable failure) throws Exception {
        CapturingFeatureContext ctx = new CapturingFeatureContext();
        new RolesAllowedDynamicFeature().configure(new jakarta.ws.rs.container.ResourceInfo() {
            @Override public java.lang.reflect.Method getResourceMethod() {
                if (failure instanceof Error error) throw error;
                throw (RuntimeException) failure;
            }
            @Override public Class<?> getResourceClass() { return OpenResource.class; }
        }, ctx);

        assertEquals(1, ctx.registered.size());
        assertEquals(403, statusFor((ContainerRequestFilter) ctx.registered.get(0), user("alice", "admin")));
    }

    // --- method level ---

    @Test
    void rolesAllowed_grantsMatchingRole_rejectsOthers() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("bob", "user")));   // authenticated, wrong role
        assertEquals(401, statusFor(filter, null));                   // not authenticated
    }

    @Test
    void permitAll_registersNoFilter() throws Exception {
        assertNull(filterFor(OpenResource.class, "open"));
    }

    @Test
    void denyAll_alwaysForbidden() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "forbidden");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin"))); // even an admin is denied
    }

    @Test
    void unannotatedMethodOnOpenClass_isOpen() throws Exception {
        assertNull(filterFor(OpenResource.class, "unannotated"));
    }

    // --- class precedence ---

    @Test
    void classLevelRolesAllowed_appliesToUnannotatedMethod() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredResource.class, "inherited");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "user")));
        assertEquals(403, statusFor(filter, user("bob", "guest")));
    }

    @Test
    void methodPermitAll_overridesClassRolesAllowed() throws Exception {
        assertNull(filterFor(SecuredResource.class, "openMethod"));
    }

    @Test
    void methodRolesAllowed_overridesClassRolesAllowed() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredResource.class, "elevated");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("carol", "user"))); // class role "user" is no longer sufficient
    }

    // --- the challenge of a refusal (RFC 6750 §3) ---

    private static String challengeFor(ContainerRequestFilter filter, SecurityContext sc) throws Exception {
        FakeRequestContext rc = new FakeRequestContext().securityContext(sc);
        filter.filter(rc); // ContainerRequestFilter#filter declares throws IOException
        return rc.challenge();
    }

    @Test
    void callerWithoutAToken_isToldTheSchemeAndNoError() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");

        assertEquals("Bearer realm=\"MP-JWT\"", challengeFor(filter, null));
    }

    @Test
    void tokenWithoutTheRole_isToldItsScopeIsInsufficient() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");

        assertEquals("Bearer realm=\"MP-JWT\", error=\"insufficient_scope\"", challengeFor(filter, user("bob", "user")));
    }

    /** No token opens a {@code @DenyAll} method, so none is asked for. */
    @Test
    void denyAll_challengesNobody() throws Exception {
        assertNull(challengeFor(filterFor(OpenResource.class, "forbidden"), user("alice", "admin")));
    }

    /** A caller another mechanism authenticated has no token to replace. */
    @Test
    void callerOfAnotherMechanismWithoutTheRole_isNotChallenged() throws Exception {
        SecurityContext basic = new SecurityContext() {
            @Override public java.security.Principal getUserPrincipal() { return () -> "carol"; }
            @Override public boolean isUserInRole(String role) { return false; }
            @Override public boolean isSecure() { return false; }
            @Override public String getAuthenticationScheme() { return BASIC_AUTH; }
        };

        assertNull(challengeFor(filterFor(OpenResource.class, "adminOnly"), basic));
    }
}
