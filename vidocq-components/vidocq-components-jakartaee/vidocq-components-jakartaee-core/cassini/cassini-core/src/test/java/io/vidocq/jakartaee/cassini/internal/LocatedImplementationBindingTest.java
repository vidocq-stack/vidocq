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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * §3.6, §6.5.2, §6.5.5: the method a sub-resource locator leads to is known by its JAX-RS annotations, often on an
 * interface or an abstract class, and runs on the object the locator returns. The annotations of the method of that
 * object's class count too: a {@code DynamicFeature} sees it, and its name bindings bind filters, whatever type the
 * locator declares (BUG-20261205-100). A class a container generates around it, a client proxy or an intercepted
 * subclass, does not hide it.
 */
class LocatedImplementationBindingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret {
    }

    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Audited {
    }

    /** Denies the methods that carry {@link Secret}, as a {@code @RolesAllowed} feature does. */
    @Provider
    public static final class SecretFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceMethod().isAnnotationPresent(Secret.class)) {
                context.register(new DenyFilter());
            }
        }
    }

    public static final class DenyFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    @Provider
    @Audited
    public static final class AuditedResponseFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Audited", "yes");
        }
    }

    public interface SubApi {
        @GET
        @Path("secret")
        String secret();

        @GET
        @Path("audited")
        String audited();
    }

    public static class SubImpl implements SubApi {
        @Override
        @Secret
        public String secret() {
            return "secret";
        }

        @Override
        @Audited
        public String audited() {
            return "audited";
        }
    }

    public abstract static class SubBase {
        @GET
        @Path("secret")
        public abstract String secret();
    }

    public static class SubBaseImpl extends SubBase {
        @Override
        @Secret
        public String secret() {
            return "secret";
        }
    }

    /** A class declared by a locator, and a subclass of it the locator returns. */
    public static class Plain {
        @GET
        @Path("secret")
        public String secret() {
            return "plain";
        }
    }

    public static class PlainSecured extends Plain {
        @Override
        @Secret
        public String secret() {
            return "secured";
        }
    }

    /** Named as Vauban names a client proxy: final, its overrides carry no annotation. */
    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class SubImpl_ClientProxy extends SubImpl {
        @Override
        public String secret() {
            return super.secret();
        }

        @Override
        public String audited() {
            return super.audited();
        }
    }

    /** Named as Vauban names an intercepted subclass. */
    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static class SubImpl$$Intercepted extends SubImpl {
        @Override
        public String secret() {
            return super.secret();
        }
    }

    @Path("loc")
    public static class LocatorResource {
        @Path("dyn")
        public Object dynamic() {
            return new SubImpl();
        }

        @Path("iface")
        public SubApi iface() {
            return new SubImpl();
        }

        @Path("abs")
        public SubBase abs() {
            return new SubBaseImpl();
        }

        @Path("plain")
        public Plain plain() {
            return new PlainSecured();
        }

        @Path("proxy")
        public SubApi proxy() {
            return new SubImpl_ClientProxy();
        }

        @Path("dynproxy")
        public Object dynamicProxy() {
            return new SubImpl_ClientProxy();
        }

        @Path("intercepted")
        public SubApi intercepted() {
            return new SubImpl$$Intercepted();
        }

        @Path("open")
        public SubApi open() {
            return new SubApi() {
                @Override
                public String secret() {
                    return "open";
                }

                @Override
                public String audited() {
                    return "open";
                }
            };
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(LocatorResource.class, SecretFeature.class, AuditedResponseFilter.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    /**
     * The locator returns {@code Object} ({@code dyn}), or declares an interface ({@code iface}), an abstract class
     * ({@code abs}) or a class whose subclass it returns ({@code plain}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"dyn", "iface", "abs", "plain"})
    void aLocatorDeniesWhatTheClassOfTheObjectItReturnsDenies(String locator) {
        var exchange = get("/loc/" + locator + "/secret");
        assertEquals(403, exchange.status(), exchange.responseText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"dyn", "iface"})
    void aLocatorBindsTheFiltersOfTheClassOfTheObjectItReturns(String locator) {
        var exchange = get("/loc/" + locator + "/audited");
        assertEquals("yes", exchange.responseHeader("X-Audited"), exchange.status() + " " + exchange.responseText());
    }

    @Test
    void aClientProxyDoesNotHideTheAnnotationsOfTheClassItStandsFor() {
        assertEquals(403, get("/loc/proxy/secret").status());
        assertEquals(403, get("/loc/dynproxy/secret").status());
        assertEquals("yes", get("/loc/proxy/audited").responseHeader("X-Audited"));
    }

    @Test
    void anInterceptedSubclassDoesNotHideTheAnnotationsOfItsBeanClass() {
        assertEquals(403, get("/loc/intercepted/secret").status());
    }

    @Test
    void anImplementationWithoutTheAnnotationIsNeitherDeniedNorBound() {
        var secret = get("/loc/open/secret");
        assertEquals(200, secret.status(), secret.responseText());
        var audited = get("/loc/open/audited");
        assertEquals(200, audited.status(), audited.responseText());
        assertNull(audited.responseHeader("X-Audited"));
    }
}
