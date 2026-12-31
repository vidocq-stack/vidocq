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

import io.vidocq.microprofile.cervantes.cdi.internal.JsonWebTokenProducer;
import io.vidocq.microprofile.cervantes.internal.DefaultJsonWebToken;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import jakarta.json.Json;
import org.eclipse.microprofile.jwt.Claim;
import org.eclipse.microprofile.jwt.ClaimValue;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Serializable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A claim injected by value in a bean that outlives the request is the claim of whoever made the container create the
 * bean, for every later caller (BUG-20261205-55). MicroProfile JWT 2.1, "Handling of Non-RequestScoped Injection of
 * Claim Values":
 * <ul>
 *   <li>a claim must be injectable in an {@code @ApplicationScoped} bean, and "a warning may be issued when the
 *       injection point is not a {@code ClaimValue} or {@code Provider}";</li>
 *   <li>a {@code DeploymentException} is required "for a claim value injection into Passivation capable beans, for
 *       example, {@code @SessionScoped}";</li>
 *   <li>"{@code Instance}" may be used in both.</li>
 * </ul>
 * Each case runs with the extension at the start, and from the record a build froze, which runs no extension.
 */
class ClaimScopeTest {

    private static final String LOGGER = "io.vidocq.microprofile.cervantes.cdi.internal.ClaimScopeWarning";

    @TempDir
    Path output;

    /** The loader of a start: the build's output first, where a record is, then the classes of this test. */
    private ClassLoader outputLoader() {
        try {
            return new URLClassLoader(new URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    private VaubanContainerBuilder deployment(List<Class<?>> beans) {
        var builder = VaubanContainer.builder()
                .classLoader(outputLoader())
                .addBeanClass(CervantesClaimExtension.class)
                .addBeanClass(JsonWebTokenContext.class);
        beans.forEach(builder::addBeanClass);
        return builder;
    }

    /** What the start of {@code beans} warns about, at a start that runs the extension or reads a build's record. */
    private List<String> warningsAtStart(boolean frozen, Class<?>... beans) {
        if (frozen) {
            var outcome = deployment(List.of(beans)).freezeExtensions(output);
            assertTrue(outcome.frozen(), outcome.reason());
        }
        try (var log = new CapturedLog(LOGGER); var container = deployment(List.of(beans)).build()) {
            assertEquals(frozen, container.extensionsAtStart().frozen(), "frozen");
            return log.warnings();
        }
    }

    private static void asCaller(VaubanContainer container, String upn, Runnable call) {
        container.requestContext().runInScope(() -> {
            var claims = Json.createObjectBuilder().add("upn", upn).build();
            container.select(JsonWebTokenContext.class).setToken(new DefaultJsonWebToken(claims, "raw"));
            call.run();
        });
    }

    /** The defect the warning is about, and the way out it names. */
    @Test
    void anApplicationScopedBeanKeepsTheRawClaimOfItsFirstCallerAndTheClaimValueFollowsTheCaller() {
        try (var container = deployment(List.of(WideField.class, WideLazy.class)).build()) {
            var seen = new AtomicReference<String>();
            asCaller(container, "alice", () -> container.select(WideField.class).upn());
            asCaller(container, "bob", () -> seen.set(container.select(WideField.class).upn()
                    + " " + container.select(WideLazy.class).upn()));

            assertEquals("alice bob bob bob", seen.get());
        }
    }

    static Stream<Arguments> heldClaims() {
        return Stream.of(
                held("WideField#upn", "@ApplicationScoped", WideField.class),
                held("SingletonField#upn", "@Singleton", SingletonField.class),
                held("WideConstructor#<init>", "@ApplicationScoped", WideConstructor.class),
                held("WideInitializer#init", "@ApplicationScoped", WideInitializer.class),
                held("WideOptional#upn", "@ApplicationScoped", WideOptional.class),
                held("WideProducer#greeting", "@ApplicationScoped", WideProducer.class),
                held("Caller#upn", "@ApplicationScoped", Caller.class, WideHolder.class),
                held("Caller#upn", "@Singleton", Caller.class, Middle.class, SingletonHolder.class),
                held("AuditInterceptor#upn", "@ApplicationScoped", AuditInterceptor.class, WideAudited.class));
    }

    private static Arguments held(String site, String scope, Class<?>... beans) {
        return Arguments.of(site, scope, beans);
    }

    @ParameterizedTest
    @MethodSource("heldClaims")
    void aClaimHeldByABeanThatOutlivesTheRequestIsNamedAtEveryStart(String site, String scope, Class<?>... beans) {
        for (boolean frozen : new boolean[] {false, true}) {
            var warnings = warningsAtStart(frozen, beans);

            assertEquals(1, warnings.size(), () -> "frozen " + frozen + ": " + warnings);
            var warning = warnings.getFirst();
            assertTrue(warning.contains("\n - " + ClaimScopeTest.class.getName() + "$" + site), warning);
            assertTrue(warning.contains(scope), warning);
            assertTrue(warning.contains("ClaimValue<T>"), warning);
        }
    }

    static Stream<Arguments> claimsOfTheCaller() {
        return Stream.of(
                Arguments.of("ClaimValue, Provider, Instance, Supplier", new Class<?>[] {WideLazy.class}),
                Arguments.of("JsonWebToken", new Class<?>[] {WideToken.class, JsonWebTokenProducer.class}),
                Arguments.of("@RequestScoped", new Class<?>[] {RequestField.class}),
                Arguments.of("@Dependent, held by nobody wider", new Class<?>[] {Caller.class, RequestHolder.class}),
                Arguments.of("@Dependent, looked up at each call", new Class<?>[] {Caller.class, WideLookup.class}),
                Arguments.of("@RequestScoped bean in an @ApplicationScoped one",
                        new Class<?>[] {RequestField.class, WideOfRequest.class}),
                Arguments.of("producer of a @RequestScoped bean", new Class<?>[] {RequestProducer.class}),
                Arguments.of("interceptor of a @RequestScoped bean",
                        new Class<?>[] {AuditInterceptor.class, RequestAudited.class}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("claimsOfTheCaller")
    void aClaimThatIsTheCallersIsNotReported(String name, Class<?>... beans) {
        assertEquals(List.of(), warningsAtStart(false, beans), name);
        assertEquals(List.of(), warningsAtStart(true, beans), name);
    }

    @ParameterizedTest
    @ValueSource(classes = {SessionField.class, SessionClaimValue.class})
    void aClaimInASessionScopedBeanIsRefusedWhenTheApplicationStarts(Class<?> bean) {
        var builder = deployment(List.of(bean));

        var refused = assertThrows(DeploymentException.class, builder::build);

        assertNamesTheSessionBean(bean, refused.getMessage());
    }

    /** The build says what is wrong and freezes nothing, so that no start can miss the refusal. */
    @ParameterizedTest
    @ValueSource(classes = {SessionField.class, SessionClaimValue.class})
    void aBuildReportsAClaimInASessionScopedBeanAndTheStartStillRefusesIt(Class<?> bean) {
        var outcome = deployment(List.of(bean)).freezeExtensions(output);
        var builder = deployment(List.of(bean));

        var refused = assertThrows(DeploymentException.class, builder::build);

        assertFalse(outcome.frozen());
        assertNamesTheSessionBean(bean, outcome.reason());
        assertNamesTheSessionBean(bean, refused.getMessage());
    }

    private static void assertNamesTheSessionBean(Class<?> bean, String message) {
        assertTrue(message.contains(bean.getSimpleName() + "#upn"), message);
        assertTrue(message.contains("@SessionScoped"), message);
        assertTrue(message.contains("Instance<T>"), message);
    }

    @Test
    void aSessionScopedBeanMayLookTheClaimUp() {
        assertEquals(List.of(), warningsAtStart(false, SessionLookup.class));
    }

    @ApplicationScoped
    public static class WideField {
        @Inject @Claim("upn") String upn;

        public String upn() {
            return upn;
        }
    }

    @ApplicationScoped
    public static class WideLazy {
        @Inject @Claim("upn") ClaimValue<String> value;
        @Inject @Claim("upn") Provider<String> provider;
        @Inject @Claim("upn") Instance<String> instance;
        @Inject @Claim("upn") Supplier<String> supplier;

        public String upn() {
            assertEquals(value.getValue(), supplier.get());
            return String.join(" ", value.getValue(), provider.get(), instance.get());
        }
    }

    @ApplicationScoped
    public static class WideToken {
        @Inject JsonWebToken token;
    }

    @Singleton
    public static class SingletonField {
        @Inject @Claim("upn") String upn;
    }

    @ApplicationScoped
    public static class WideConstructor {
        String upn;

        public WideConstructor() {
            // for the client proxy
        }

        @Inject
        public WideConstructor(@Claim("upn") String upn) {
            this.upn = upn;
        }
    }

    @ApplicationScoped
    public static class WideInitializer {
        String upn;

        @Inject
        public void init(@Claim("upn") String upn) {
            this.upn = upn;
        }
    }

    @ApplicationScoped
    public static class WideOptional {
        @Inject @Claim("upn") Optional<String> upn;
    }

    public static class Greeting {
        public String text() {
            return "hello";
        }
    }

    @Dependent
    public static class WideProducer {
        @Produces
        @ApplicationScoped
        public Greeting greeting(@Claim("upn") String upn) {
            return new Greeting();
        }
    }

    @Dependent
    public static class RequestProducer {
        @Produces
        @RequestScoped
        public Greeting greeting(@Claim("upn") String upn) {
            return new Greeting();
        }
    }

    @Dependent
    public static class Caller {
        @Inject @Claim("upn") String upn;
    }

    @Dependent
    public static class Middle {
        @Inject Caller caller;
    }

    @ApplicationScoped
    public static class WideHolder {
        @Inject Caller caller;
    }

    @Singleton
    public static class SingletonHolder {
        @Inject Middle middle;
    }

    @RequestScoped
    public static class RequestHolder {
        @Inject Caller caller;
    }

    @ApplicationScoped
    public static class WideLookup {
        @Inject Provider<Caller> caller;
    }

    @RequestScoped
    public static class RequestField {
        @Inject @Claim("upn") String upn;
    }

    @ApplicationScoped
    public static class WideOfRequest {
        @Inject RequestField caller;
    }

    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Audited {
    }

    @Audited
    @Interceptor
    @Priority(Interceptor.Priority.APPLICATION)
    public static class AuditInterceptor {
        @Inject @Claim("upn") String upn;

        @AroundInvoke
        public Object audit(InvocationContext context) throws Exception {
            return context.proceed();
        }
    }

    @ApplicationScoped
    public static class WideAudited {
        @Audited
        public String call() {
            return "called";
        }
    }

    @Audited
    @RequestScoped
    public static class RequestAudited {
        public String call() {
            return "called";
        }
    }

    @SessionScoped
    public static class SessionField implements Serializable {
        @Inject @Claim("upn") String upn;
    }

    @SessionScoped
    public static class SessionClaimValue implements Serializable {
        @Inject @Claim("upn") transient ClaimValue<String> upn;
    }

    @SessionScoped
    public static class SessionLookup implements Serializable {
        @Inject @Claim("upn") transient Instance<String> upn;
    }
}
