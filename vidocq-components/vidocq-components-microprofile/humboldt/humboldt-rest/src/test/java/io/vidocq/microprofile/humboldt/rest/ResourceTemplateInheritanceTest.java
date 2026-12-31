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
package io.vidocq.microprofile.humboldt.rest;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Jakarta REST 4.0 §3.6: a resource method may take its JAX-RS annotations from the method it implements or
 * overrides. {@code ResourceInfo.getResourceMethod()} names the method the request runs, the implementation, since
 * Cassini BUG-20261204-13: its {@code @Path} is read where §3.6 finds it, or {@code http.route} loses the method part
 * (BUG-20261205-97).
 */
class ResourceTemplateInheritanceTest {

    public interface AccountApi {
        @GET
        @Path("{id}")
        String get(@PathParam("id") long id);

        @GET
        @Path("{id}/owner")
        String owner(@PathParam("id") long id);
    }

    public abstract static class AccountBase implements AccountApi {
        @Override
        @GET
        @Path("by-number/{id}")
        public abstract String owner(@PathParam("id") long id);
    }

    @Path("accounts")
    public static class AccountResource extends AccountBase {
        @Override
        public String get(long id) {
            return "account";
        }

        @Override
        public String owner(long id) {
            return "owner";
        }
    }

    @Path("plain")
    public static class PlainResource implements AccountApi {
        @Override
        @GET
        public String get(long id) {
            return "plain";
        }

        @Override
        public String owner(long id) {
            return "owner";
        }
    }

    @Test
    void thePathOfAnImplementedInterfaceMethodCounts() throws NoSuchMethodException {
        assertEquals("/accounts/{id}", HumboldtServerRequestFilter.resourceTemplate(AccountResource.class,
                AccountResource.class.getMethod("get", long.class)));
    }

    @Test
    void aSuperclassMethodWinsOverAnInterfaceMethod() throws NoSuchMethodException {
        assertEquals("/accounts/by-number/{id}", HumboldtServerRequestFilter.resourceTemplate(AccountResource.class,
                AccountResource.class.getMethod("owner", long.class)));
    }

    @Test
    void aMethodWithJaxRsAnnotationsOfItsOwnIgnoresTheInheritedOnes() throws NoSuchMethodException {
        assertEquals("/plain", HumboldtServerRequestFilter.resourceTemplate(PlainResource.class,
                PlainResource.class.getMethod("get", long.class)));
    }

    @Test
    void theAnnotatedMethodItselfStillCounts() throws NoSuchMethodException {
        assertEquals("/accounts/{id}", HumboldtServerRequestFilter.resourceTemplate(AccountResource.class,
                AccountApi.class.getMethod("get", long.class)));
    }
}
