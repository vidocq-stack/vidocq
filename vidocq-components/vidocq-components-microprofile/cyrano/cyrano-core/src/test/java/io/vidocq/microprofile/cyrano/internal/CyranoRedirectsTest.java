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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.vidocq.microprofile.cyrano.internal.gen.ClientProxyRegistry;
import io.vidocq.microprofile.cyrano.runtime.ProviderInstantiator;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.eclipse.microprofile.rest.client.annotation.RegisterClientHeaders;
import org.eclipse.microprofile.rest.client.ext.DefaultClientHeadersFactoryImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * With {@code followRedirects}, Cyrano follows the redirections itself, at most five of them: a hop to another origin
 * does not carry the credentials of the call, and two settings narrow where a redirection may lead.
 */
@Timeout(30)
class CyranoRedirectsTest {

    static final String SAME_ORIGIN_ONLY = "io.vidocq.cyrano.redirects.same-origin-only";
    static final String REFUSE_PRIVATE = "io.vidocq.cyrano.redirects.refuse-private-addresses";
    private static final String TRACE = "X-Trace";

    @Path("/")
    public interface Api {
        @GET
        @Path("{name}")
        Response get(@PathParam("name") String name, @HeaderParam("Authorization") String authorization,
                     @HeaderParam("Cookie") String cookie, @HeaderParam("Proxy-Authorization") String proxy,
                     @HeaderParam("X-Other") String other);

        @GET
        @Path("{name}")
        CompletionStage<Response> getAsync(@PathParam("name") String name,
                                           @HeaderParam("Authorization") String authorization);

        @POST
        @Path("{name}")
        Response post(@PathParam("name") String name, String body);
    }

    @Path("/")
    @RegisterClientHeaders
    public interface PropagatingApi {
        @GET
        @Path("{name}")
        Response get(@PathParam("name") String name);
    }

    /** A request a test server received. */
    record Seen(String method, String path, Headers headers, String body) { }

    private HttpServer first;
    private HttpServer second;
    private final List<Seen> seenByFirst = new CopyOnWriteArrayList<>();
    private final List<Seen> seenBySecond = new CopyOnWriteArrayList<>();
    /** Where a path of the first server leads: a status and a Location, by path. */
    private final Map<String, String> redirects = new ConcurrentHashMap<>();

    @BeforeAll
    static void installRuntimeDelegate() {
        TestRuntimeDelegate.install();
    }

    @BeforeEach
    void start() throws IOException {
        first = server(seenByFirst, true);
        second = server(seenBySecond, false);
    }

    @AfterEach
    void stop() {
        first.stop(0);
        second.stop(0);
    }

    private HttpServer server(List<Seen> seen, boolean redirecting) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            seen.add(new Seen(exchange.getRequestMethod(), path, new Headers(exchange.getRequestHeaders()), body));
            String answer = redirecting ? redirects.get(path) : null;
            byte[] payload;
            if (answer == null) {
                payload = ("final " + path).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
            } else {
                String[] statusAndLocation = answer.split(" ", 2);
                exchange.getResponseHeaders().add("Location", statusAndLocation[1]);
                payload = "moved".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(Integer.parseInt(statusAndLocation[0]), payload.length);
            }
            try (var out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return server;
    }

    private URI firstUri() {
        return URI.create("http://127.0.0.1:" + first.getAddress().getPort());
    }

    private URI secondUri() {
        return URI.create("http://127.0.0.1:" + second.getAddress().getPort());
    }

    private Api client(Map<String, Object> properties) {
        RestClientBuilder builder = new CyranoRestClientBuilder().baseUri(firstUri()).followRedirects(true);
        properties.forEach(builder::property);
        return builder.build(Api.class);
    }

    private static Seen only(List<Seen> seen) {
        assertEquals(1, seen.size(), () -> "requests seen: " + seen);
        return seen.get(0);
    }

    private static String call(Api api, String name) {
        try (Response response = api.get(name, "Bearer token", "session=1", "Basic proxy", "kept")) {
            assertEquals(200, response.getStatus());
            return response.readEntity(String.class);
        }
    }

    @Test
    void aHopToAnotherOriginCarriesNeitherTheCredentialsNorTheCookies() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));

        assertEquals("final /target", call(client(Map.of()), "start"));

        Seen hop = only(seenBySecond);
        assertNull(hop.headers().getFirst("Authorization"));
        assertNull(hop.headers().getFirst("Cookie"));
        assertNull(hop.headers().getFirst("Proxy-Authorization"));
        assertEquals("kept", hop.headers().getFirst("X-Other"));
        assertEquals("Bearer token", only(seenByFirst.subList(0, 1)).headers().getFirst("Authorization"));
    }

    @Test
    void aHopToTheSameOriginKeepsTheCredentials() {
        redirects.put("/start", "302 /target");

        assertEquals("final /target", call(client(Map.of()), "start"));

        Seen hop = seenByFirst.get(1);
        assertEquals("/target", hop.path());
        assertEquals("Bearer token", hop.headers().getFirst("Authorization"));
        assertEquals("session=1", hop.headers().getFirst("Cookie"));
        assertEquals(seenByFirst.get(0).headers().getFirst("Proxy-Authorization"),
                hop.headers().getFirst("Proxy-Authorization"), "what the call sent, the hop sends");
        assertEquals("kept", hop.headers().getFirst("X-Other"));
    }

    @Test
    void theOriginIsTheSchemeTheHostAndThePort() {
        // localhost is not 127.0.0.1, although both reach the same server: another host is another origin.
        redirects.put("/start", "302 http://localhost:" + first.getAddress().getPort() + "/target");

        assertEquals("final /target", call(client(Map.of()), "start"));

        assertNull(seenByFirst.get(1).headers().getFirst("Authorization"));
    }

    @Test
    void theHeadersTheInboundRequestPropagatedAreDroppedAcrossOriginsToo() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));
        redirects.put("/same", "302 /target");
        MultivaluedMap<String, String> inbound = new MultivaluedHashMap<>();
        inbound.putSingle("x-trace", "t1");
        PropagatingApi client = propagatingClient(inbound);

        propagating(TRACE, () -> {
            try (Response response = client.get("start")) {
                assertEquals(200, response.getStatus());
            }
            try (Response response = client.get("same")) {
                assertEquals(200, response.getStatus());
            }
        });

        assertNull(only(seenBySecond).headers().getFirst(TRACE));
        assertEquals("t1", seenByFirst.get(0).headers().getFirst(TRACE));
        assertEquals("t1", seenByFirst.get(seenByFirst.size() - 1).headers().getFirst(TRACE));
        assertEquals("/target", seenByFirst.get(seenByFirst.size() - 1).path());
    }

    private PropagatingApi propagatingClient(MultivaluedMap<String, String> inbound) {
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
        var resolved = ClientProxyRegistry.resolve(PropagatingApi.class);
        var configuration = new CyranoClientConfiguration();
        configuration.setFollowRedirects(true);
        var handler = new CyranoInvocationHandler(firstUri(), resolved.specs(),
                new CyranoHttpTransport(configuration), configuration, instantiator);
        return PropagatingApi.class.cast(resolved.instantiator().apply(handler));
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
    void fiveRedirectionsAreFollowed() {
        for (int i = 0; i < 5; i++) {
            redirects.put("/h" + i, "302 /h" + (i + 1));
        }

        assertEquals("final /h5", call(client(Map.of()), "h0"));

        assertEquals(6, seenByFirst.size());
    }

    @Test
    void aSixthRedirectionFailsTheCall() {
        for (int i = 0; i < 6; i++) {
            redirects.put("/h" + i, "302 /h" + (i + 1));
        }
        Api api = client(Map.of());

        ProcessingException failure = assertThrows(ProcessingException.class, () -> call(api, "h0"));

        IOException cause = assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(cause.getMessage().contains("5"), cause.getMessage());
        assertEquals(6, seenByFirst.size(), "the sixth answer was not followed");
    }

    @Test
    void aRedirectionInALoopEndsAfterFiveHops() {
        redirects.put("/loop", "302 /loop");
        Api api = client(Map.of());

        assertThrows(ProcessingException.class, () -> call(api, "loop"));

        assertEquals(6, seenByFirst.size());
    }

    @Test
    void sameOriginOnlyRefusesARedirectionToAnotherOrigin() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));
        Api api = client(Map.of(SAME_ORIGIN_ONLY, true));

        ProcessingException failure = assertThrows(ProcessingException.class, () -> call(api, "start"));

        IOException cause = assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(cause.getMessage().contains(SAME_ORIGIN_ONLY), cause.getMessage());
        assertTrue(seenBySecond.isEmpty());
    }

    @Test
    void sameOriginOnlyFollowsARedirectionToTheSameOrigin() {
        redirects.put("/start", "302 /target");

        assertEquals("final /target", call(client(Map.of(SAME_ORIGIN_ONLY, "true")), "start"));
    }

    @Test
    void refusePrivateAddressesRefusesARedirectionToALoopbackAddress() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));
        Api api = client(Map.of(REFUSE_PRIVATE, true));

        ProcessingException failure = assertThrows(ProcessingException.class, () -> call(api, "start"));

        IOException cause = assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(cause.getMessage().contains(REFUSE_PRIVATE), cause.getMessage());
        assertTrue(seenBySecond.isEmpty());
    }

    @Test
    void refusePrivateAddressesRefusesAHostNameThatResolvesToALoopbackAddress() {
        redirects.put("/start", "302 http://localhost:" + second.getAddress().getPort() + "/target");
        Api api = client(Map.of(REFUSE_PRIVATE, true));

        assertThrows(ProcessingException.class, () -> call(api, "start"));

        assertTrue(seenBySecond.isEmpty());
    }

    @Test
    void refusePrivateAddressesLeavesTheOriginOfTheCallAlone() {
        // The service the client is built for may be on a private address: a redirection within it is not a change.
        redirects.put("/start", "302 /target");

        assertEquals("final /target", call(client(Map.of(REFUSE_PRIVATE, true)), "start"));
    }

    @Test
    void withoutTheSettingsARedirectionToALoopbackAddressOfAnotherOriginIsFollowed() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));

        assertEquals("final /target", call(client(Map.of()), "start"));
    }

    @Test
    void aSettingThatIsNotABooleanFailsTheBuild() {
        RestClientBuilder builder = new CyranoRestClientBuilder().baseUri(firstUri()).followRedirects(true)
                .property(SAME_ORIGIN_ONLY, "maybe");

        assertThrows(IllegalArgumentException.class, () -> builder.build(Api.class));
    }

    @Test
    void aRedirectionIsNotFollowedWhenTheClientDoesNotAskForIt() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));
        Api api = new CyranoRestClientBuilder().baseUri(firstUri()).build(Api.class);

        try (Response response = api.get("start", null, null, null, null)) {
            assertEquals(302, response.getStatus());
        }
        assertTrue(seenBySecond.isEmpty());
    }

    @Test
    void aRedirectionWithoutALocationIsTheAnswer() {
        redirects.put("/start", "302 ");
        Api api = client(Map.of());

        try (Response response = api.get("start", null, null, null, null)) {
            assertEquals(302, response.getStatus());
            assertEquals("moved", response.readEntity(String.class));
        }
    }

    @Test
    void aPostMovedWith302IsRepeatedAsAGetWithoutItsBody() {
        redirects.put("/start", "302 /target");

        try (Response response = client(Map.of()).post("start", "payload")) {
            assertEquals(200, response.getStatus());
        }

        Seen hop = seenByFirst.get(1);
        assertEquals("GET", hop.method());
        assertEquals("", hop.body());
        assertNull(hop.headers().getFirst("Content-Type"));
    }

    @Test
    void aPostMovedWith303IsRepeatedAsAGet() {
        redirects.put("/start", "303 /target");

        try (Response response = client(Map.of()).post("start", "payload")) {
            assertEquals(200, response.getStatus());
        }

        assertEquals("GET", seenByFirst.get(1).method());
    }

    @Test
    void aPostMovedWith307IsRepeatedWithItsBody() {
        redirects.put("/start", "307 /target");

        try (Response response = client(Map.of()).post("start", "payload")) {
            assertEquals(200, response.getStatus());
        }

        Seen hop = seenByFirst.get(1);
        assertEquals("POST", hop.method());
        assertEquals("payload", hop.body());
    }

    @Test
    void aPostMovedWith308IsRepeatedWithItsBody() {
        redirects.put("/start", "308 /target");

        try (Response response = client(Map.of()).post("start", "payload")) {
            assertEquals(200, response.getStatus());
        }

        assertEquals("payload", seenByFirst.get(1).body());
    }

    @Test
    void anAsynchronousCallFollowsTheRedirectionsAndDropsTheCredentialsAcrossOrigins() throws Exception {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));

        try (Response response = client(Map.of()).getAsync("start", "Bearer token")
                .toCompletableFuture().get(10, TimeUnit.SECONDS)) {
            assertEquals(200, response.getStatus());
        }

        assertNull(only(seenBySecond).headers().getFirst("Authorization"));
    }

    @Test
    void anAsynchronousCallFailsPastFiveRedirections() {
        redirects.put("/loop", "302 /loop");
        CompletionStage<Response> stage = client(Map.of()).getAsync("loop", null);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stage.toCompletableFuture().get(10, TimeUnit.SECONDS));

        assertInstanceOf(IOException.class, failure.getCause());
        assertEquals(6, seenByFirst.size());
    }

    @Test
    void anAsynchronousCallRefusedByASettingFails() {
        redirects.put("/start", "302 " + secondUri().resolve("/target"));
        CompletionStage<Response> stage = client(Map.of(SAME_ORIGIN_ONLY, true)).getAsync("start", null);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stage.toCompletableFuture().get(10, TimeUnit.SECONDS));

        assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(seenBySecond.isEmpty());
    }
}
