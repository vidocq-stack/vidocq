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
package io.vidocq.microprofile.cyrano.internal;

import io.vidocq.microprofile.cyrano.internal.gen.ClientProxyRegistry;
import io.vidocq.microprofile.cyrano.runtime.ProviderInstantiator;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.eclipse.microprofile.rest.client.annotation.RegisterClientHeaders;
import org.eclipse.microprofile.rest.client.ext.ClientHeadersFactory;
import org.eclipse.microprofile.rest.client.ext.DefaultClientHeadersFactoryImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code @RegisterClientHeaders} (MicroProfile Rest Client 4.0, "Specifying Additional Client Headers"): without a
 * value, the {@link DefaultClientHeadersFactoryImpl} propagates the inbound headers the configuration names; with a
 * class, this one receives the inbound headers and answers the headers to send (BUG-20261205-57).
 */
class ClientHeadersFactoryTest {

    private static final String TRACE = "X-Trace";
    private static final String OWN = "X-Own";

    private final RecordingHttpServer server = new RecordingHttpServer();

    @BeforeAll
    static void installRuntimeDelegate() {
        TestRuntimeDelegate.install();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Path("/api")
    @RegisterClientHeaders
    public interface DefaultFactoryApi {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        String get(@HeaderParam(OWN) String own);
    }

    /** Sends only what it names: the trace of the inbound request, under another name. */
    public static final class RenamingFactory implements ClientHeadersFactory {
        @Override
        public MultivaluedMap<String, String> update(MultivaluedMap<String, String> incoming,
                                                     MultivaluedMap<String, String> outgoing) {
            MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
            sent.put("X-Parent-Trace", incoming.get(TRACE));
            return sent;
        }
    }

    @Path("/api")
    @RegisterClientHeaders(RenamingFactory.class)
    public interface CustomFactoryApi {
        @GET
        String get(@HeaderParam(OWN) String own);
    }

    /** A client called while a Jakarta REST request with these headers is served. */
    private <T> T clientServing(MultivaluedMap<String, String> inbound, Class<T> api) {
        ProviderInstantiator plain = ProviderInstantiator.defaultInstantiator();
        ProviderInstantiator instantiator = new ProviderInstantiator() {
            @Override
            public Object create(Class<?> componentClass) {
                return plain.create(componentClass);
            }

            @Override
            public MultivaluedMap<String, String> inboundHeaders() {
                return inbound;
            }
        };
        var resolved = ClientProxyRegistry.resolve(api);
        var configuration = new CyranoClientConfiguration();
        var handler = new CyranoInvocationHandler(server.baseUri(), resolved.specs(),
                new CyranoHttpTransport(configuration), configuration, instantiator);
        return api.cast(resolved.instantiator().apply(handler));
    }

    private static void propagating(String names, Runnable call) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        ConfigProviderResolver resolver = ConfigProviderResolver.instance();
        Config config = resolver.getBuilder()
                .withSources(new CyranoRestClientBuilderMpConfigTest.MapSource(
                        Map.of(DefaultClientHeadersFactoryImpl.PROPAGATE_PROPERTY, names)))
                .forClassLoader(loader)
                .build();
        resolver.registerConfig(config, loader);
        try {
            call.run();
        } finally {
            resolver.releaseConfig(config);
        }
    }

    @Test
    void theDefaultFactoryLeavesTheHeadersOfACallOutsideARequestAlone() {
        DefaultFactoryApi client = RestClientBuilder.newBuilder().baseUri(server.baseUri())
                .build(DefaultFactoryApi.class);

        propagating(TRACE, () -> client.get("mine"));

        assertEquals("mine", server.last().header(OWN));
        assertEquals(MediaType.TEXT_PLAIN, server.last().header("Accept"));
        assertNull(server.last().header(TRACE));
    }

    @Test
    void theDefaultFactoryPropagatesTheConfiguredHeadersWhateverTheirCase() {
        MultivaluedMap<String, String> inbound = new MultivaluedHashMap<>();
        inbound.put("x-trace", List.of("t1", "t2")); // HTTP/2 sends the names in lower case
        inbound.putSingle("Cookie", "kept=here");
        DefaultFactoryApi client = clientServing(inbound, DefaultFactoryApi.class);

        propagating(TRACE, () -> client.get("mine"));

        assertEquals(List.of("t1", "t2"), server.last().headers().get(TRACE));
        assertEquals("mine", server.last().header(OWN));
        assertEquals(MediaType.TEXT_PLAIN, server.last().header("Accept"));
        assertNull(server.last().header("Cookie"));
    }

    @Test
    void aPropagatedHeaderReplacesTheOneOfTheCall() {
        MultivaluedMap<String, String> inbound = new MultivaluedHashMap<>();
        inbound.putSingle(OWN, "inbound");
        DefaultFactoryApi client = clientServing(inbound, DefaultFactoryApi.class);

        propagating("x-own", () -> client.get("mine"));

        assertEquals(List.of("inbound"), server.last().headers().get(OWN));
    }

    @Test
    void aFactoryOfTheApplicationReceivesTheInboundHeadersAndAnswersTheFinalOnes() {
        MultivaluedMap<String, String> inbound = new MultivaluedHashMap<>();
        inbound.putSingle(TRACE, "t1");

        clientServing(inbound, CustomFactoryApi.class).get("mine");

        assertEquals("t1", server.last().header("X-Parent-Trace"));
        assertNull(server.last().header(OWN), "the factory answers the final headers");
    }
}
