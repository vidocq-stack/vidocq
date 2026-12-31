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
package io.vidocq.microprofile.grimm.internal.scanner;

import io.vidocq.microprofile.grimm.internal.config.ScanConfig;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.annotations.enums.ParameterIn;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code @BeanParam} arguments of {@link JaxRsResourceScanner} (Jakarta REST 4.0 §3.2 and MP OpenAPI 4.2
 * §5.1): the parameters a bean carries are parameters of the operation, its form fields properties of
 * the form request body, and the bean itself is never the request body.
 */
class JaxRsResourceScannerBeanParamTest {

    private static final String DONE = "done";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String SEARCH = "/search";
    private static final String X_TENANT = "X-Tenant";
    private static final String LIMIT = "limit";

    private static OpenAPI scan(Class<?> resource) {
        return new AnnotationScanner(ScanConfig.defaultConfig()).scanClasses(List.of(resource));
    }

    private static Map<String, org.eclipse.microprofile.openapi.models.parameters.Parameter> parametersOf(
            Operation operation) {
        assertNotNull(operation.getParameters());
        return operation.getParameters().stream()
                .collect(Collectors.toMap(p -> p.getName() + ":" + p.getIn().name(), Function.identity()));
    }

    private static List<String> namesOf(Operation operation) {
        assertNotNull(operation.getParameters());
        return operation.getParameters().stream().map(p -> p.getName() + ":" + p.getIn().name()).toList();
    }

    /** The parent of a bean: its fields and setters are the bean's too. */
    public static class PagingBean {
        @QueryParam(LIMIT)
        @NotNull
        Integer limit;

        Integer offset;

        @QueryParam("offset")
        public void setOffset(Integer offset) {
            this.offset = offset;
        }
    }

    /** A bean whose parameters sit on fields, a setter, a constructor and a nested bean. */
    public static class SearchBean extends PagingBean {
        @PathParam("tenant")
        String tenant;

        @HeaderParam(X_TENANT)
        String tenantHeader;

        @CookieParam("session")
        String session;

        @QueryParam("secret")
        @Parameter(hidden = true)
        String secret;

        @QueryParam("q")
        @Parameter(description = "Search text")
        String text;

        @MatrixParam("lang")
        String lang;

        @Context
        UriInfo uriInfo;

        String notAParameter;

        static String constant;

        @BeanParam
        SortBean sort;

        String sortOrder;

        public SearchBean(@HeaderParam("X-Request-Id") String requestId) {
            this.notAParameter = requestId;
        }

        @QueryParam("order")
        public void setSortOrder(String sortOrder) {
            this.sortOrder = sortOrder;
        }

        public void setNotAParameter(String value) {
            this.notAParameter = value;
        }
    }

    /** A nested bean that refers to itself: the walk must stop. */
    public static class SortBean {
        @QueryParam("sort")
        @Parameter(description = "From the bean")
        String sort;

        @BeanParam
        SortBean self;
    }

    @Path(SEARCH)
    static class SearchResource {
        @GET
        @Path("{tenant}")
        @Parameter(name = "debug", hidden = true)
        @Parameter(name = "session", in = ParameterIn.COOKIE, hidden = true)
        public String search(@BeanParam SearchBean bean, @QueryParam("debug") String debug) {
            return DONE;
        }

        @POST
        public String create(@BeanParam SortBean bean) {
            return DONE;
        }

        @GET
        @Path("dedup")
        public String dedup(@QueryParam("sort") @Parameter(description = "From the method") String sort,
                            @BeanParam SortBean bean) {
            return DONE;
        }
    }

    @Test
    void beanParametersArePublishedAsOperationParameters() {
        Operation get = scan(SearchResource.class).getPaths().getPathItem(SEARCH + "/{tenant}").getGET();

        // In a stable order: fields by name, then setters by name, from the class up to its superclasses,
        // then the constructor parameters. The session cookie is hidden by the method.
        assertEquals(List.of("sort:QUERY", "tenant:PATH", "X-Tenant:HEADER", "q:QUERY", "order:QUERY",
                "limit:QUERY", "offset:QUERY", "X-Request-Id:HEADER"), namesOf(get));
        var parameters = parametersOf(get);
        assertEquals(true, parameters.get("tenant:PATH").getRequired());
        assertEquals(true, parameters.get("limit:QUERY").getRequired());
        assertEquals("Search text", parameters.get("q:QUERY").getDescription());
        assertNotNull(parameters.get("order:QUERY").getSchema());
        // The bean is not the request body.
        assertNull(get.getRequestBody());
    }

    @Test
    void aBeanAloneIsNeverTheRequestBody() {
        Operation post = scan(SearchResource.class).getPaths().getPathItem(SEARCH).getPOST();

        assertNull(post.getRequestBody());
        assertEquals(List.of("sort:QUERY"), namesOf(post));
    }

    @Test
    void aParameterDeclaredTwiceIsPublishedOnceTheFirstWins() {
        Operation get = scan(SearchResource.class).getPaths().getPathItem(SEARCH + "/dedup").getGET();

        assertEquals(List.of("sort:QUERY"), namesOf(get));
        assertEquals("From the method", get.getParameters().getFirst().getDescription());
    }

    /** Two beans that refer to each other. */
    public static class CycleA {
        @QueryParam("a")
        String a;

        @BeanParam
        CycleB b;
    }

    public static class CycleB {
        @HeaderParam("X-B")
        String b;

        @BeanParam
        CycleA back;
    }

    @Path("/cycle")
    static class CycleResource {
        @GET
        public String get(@BeanParam CycleA bean) {
            return DONE;
        }
    }

    @Test
    void beansThatReferToEachOtherAreWalkedOnce() {
        Operation get = scan(CycleResource.class).getPaths().getPathItem("/cycle").getGET();

        assertEquals(List.of("a:QUERY", "X-B:HEADER"), namesOf(get));
    }

    /** A bean carrying form fields, one of them hidden. */
    public static class LoginForm {
        @FormParam("user")
        String user;

        @FormParam("password")
        String password;

        @FormParam("debugBypass")
        @Parameter(hidden = true)
        boolean debugBypass;

        @HeaderParam(X_TENANT)
        String tenant;
    }

    public static final class Pet {
        public String name;
    }

    @Path("/login")
    static class LoginResource {
        @POST
        public String login(@BeanParam LoginForm form, @FormParam("remember") boolean remember) {
            return DONE;
        }

        @POST
        @Path("pets")
        public String withEntity(@BeanParam LoginForm form, Pet pet) {
            return DONE;
        }
    }

    @Test
    void beanFormFieldsArePropertiesOfTheFormBody() {
        Operation post = scan(LoginResource.class).getPaths().getPathItem("/login").getPOST();

        var form = post.getRequestBody().getContent().getMediaType(FORM).getSchema();
        assertEquals(Set.of("user", "password", "remember"), form.getProperties().keySet());
        assertEquals(Set.of("X-Tenant:HEADER"), parametersOf(post).keySet());
    }

    @Test
    void theEntityArgumentNextToABeanIsTheRequestBody() {
        Operation post = scan(LoginResource.class).getPaths().getPathItem("/login/pets").getPOST();

        var json = post.getRequestBody().getContent().getMediaType("application/json").getSchema();
        assertNotNull(json);
        assertNull(post.getRequestBody().getContent().getMediaType(FORM));
        assertEquals(Set.of("X-Tenant:HEADER"), parametersOf(post).keySet());
    }

    /** A nested bean whose only parameter sits on its constructor. */
    public static class InnerBean {
        final String value;

        public InnerBean(@QueryParam("inner") String value) {
            this.value = value;
        }
    }

    /** A generic bean: a type variable or an array marked {@code @BeanParam} carries nothing to read. */
    public static class GenericBean<T> {
        @QueryParam("g")
        String g;

        @BeanParam
        T nested;

        @BeanParam
        String[] array;

        @BeanParam
        InnerBean inner;
    }

    @Path("/generic")
    static class GenericResource {
        @GET
        public String get(@BeanParam GenericBean<SortBean> bean) {
            return DONE;
        }
    }

    @Test
    void aGenericBeanIsReadThroughItsRawClass() {
        Operation get = scan(GenericResource.class).getPaths().getPathItem("/generic").getGET();

        assertNull(get.getRequestBody());
        assertEquals(Set.of("g:QUERY", "inner:QUERY"), parametersOf(get).keySet());
    }

    @Path("/matrix")
    static class MatrixResource {
        @GET
        public String get(@MatrixParam("m") String m, @QueryParam("q") String q) {
            return DONE;
        }
    }

    @Test
    void aMatrixArgumentIsNotTheRequestBody() {
        Operation get = scan(MatrixResource.class).getPaths().getPathItem("/matrix").getGET();

        assertNull(get.getRequestBody());
        assertEquals(Set.of("q:QUERY"), parametersOf(get).keySet());
    }

    @Test
    void beanFormBodyWithoutSchemaGenerator() {
        OpenAPI model = OASFactory.createObject(OpenAPI.class);

        new JaxRsResourceScanner().scan(LoginResource.class, model);

        var body = model.getPaths().getPathItem("/login").getPOST().getRequestBody();
        assertNull(body.getContent().getMediaType(FORM).getSchema());
    }
}
