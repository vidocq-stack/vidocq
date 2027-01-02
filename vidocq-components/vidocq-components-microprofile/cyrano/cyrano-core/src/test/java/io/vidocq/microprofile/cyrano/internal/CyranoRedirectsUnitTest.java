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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The rules of {@link CyranoRedirects}, and the transport that applies them. */
@Timeout(30)
class CyranoRedirectsUnitTest {

    private static final String A = "http://a.example:8080/path";

    private static CyranoRedirects following(Map<String, Object> properties) {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        configuration.setFollowRedirects(true);
        properties.forEach(configuration::putProperty);
        return CyranoRedirects.of(configuration);
    }

    private static HttpRequest request(String uri) {
        return HttpRequest.newBuilder(URI.create(uri))
                .header("Authorization", "Bearer token")
                .header("Cookie", "s=1")
                .header("Proxy-Authorization", "Basic x")
                .header("X-Trace", "t1")
                .header("X-Other", "kept")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("payload"))
                .build();
    }

    private record Answer(HttpRequest request, int status, HttpHeaders headers) implements HttpResponse<String> {
        Answer(HttpRequest request, int status, String location) {
            this(request, status, HttpHeaders.of(location == null ? Map.of() : Map.of("Location", List.of(location)),
                    (name, value) -> true));
        }

        @Override public int statusCode() { return status; }
        @Override public String body() { return null; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static HttpRequest followUp(CyranoRedirects redirects, String from, int status, String location,
                                        Set<String> propagated) throws IOException {
        HttpRequest sent = request(from);
        return redirects.followUp(sent, new Answer(sent, status, location), 0, propagated);
    }

    @Test
    void aHopToAnotherOriginDropsTheCredentialsAndThePropagatedHeadersOnly() throws IOException {
        HttpRequest next = followUp(following(Map.of()), A, 307, "http://b.example/x", Set.of("x-trace"));

        assertEquals(URI.create("http://b.example/x"), next.uri());
        assertEquals("POST", next.method());
        assertTrue(next.headers().firstValue("Authorization").isEmpty());
        assertTrue(next.headers().firstValue("Cookie").isEmpty());
        assertTrue(next.headers().firstValue("Proxy-Authorization").isEmpty());
        assertTrue(next.headers().firstValue("X-Trace").isEmpty());
        assertEquals("kept", next.headers().firstValue("X-Other").orElseThrow());
        assertEquals("application/json", next.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(next.bodyPublisher().isPresent());
    }

    @Test
    void aHopToTheSameOriginKeepsEveryHeader() throws IOException {
        HttpRequest next = followUp(following(Map.of()), A, 307, "/other", Set.of("x-trace"));

        assertEquals(URI.create("http://a.example:8080/other"), next.uri());
        assertEquals("Bearer token", next.headers().firstValue("Authorization").orElseThrow());
        assertEquals("s=1", next.headers().firstValue("Cookie").orElseThrow());
        assertEquals("Basic x", next.headers().firstValue("Proxy-Authorization").orElseThrow());
        assertEquals("t1", next.headers().firstValue("X-Trace").orElseThrow());
    }

    @Test
    void theDefaultPortOfTheSchemeIsPartOfTheOrigin() throws IOException {
        HttpRequest next = followUp(following(Map.of()), "https://a.example/p", 307, "https://A.EXAMPLE:443/q",
                Set.of());

        assertEquals("Bearer token", next.headers().firstValue("Authorization").orElseThrow());
    }

    @Test
    void anotherPortOrAnotherSchemeIsAnotherOrigin() throws IOException {
        assertTrue(followUp(following(Map.of()), "http://a.example/p", 307, "http://a.example:8080/q", Set.of())
                .headers().firstValue("Authorization").isEmpty());
        assertTrue(followUp(following(Map.of()), "http://a.example/p", 307, "https://a.example/q", Set.of())
                .headers().firstValue("Authorization").isEmpty());
    }

    @Test
    void aPostMovedWith301Or302BecomesAGetWithoutItsEntityHeaders() throws IOException {
        for (int status : new int[] {301, 302, 303}) {
            HttpRequest next = followUp(following(Map.of()), A, status, "/other", Set.of());

            assertEquals("GET", next.method(), "status " + status);
            assertTrue(next.bodyPublisher().isEmpty() || next.bodyPublisher().get().contentLength() == 0);
            assertTrue(next.headers().firstValue("Content-Type").isEmpty());
        }
    }

    @Test
    void aGetKeepsItsMethodWith301And302ButNot303ForAnythingButHead() throws IOException {
        HttpRequest put = HttpRequest.newBuilder(URI.create(A)).PUT(HttpRequest.BodyPublishers.ofString("x")).build();
        HttpRequest head = HttpRequest.newBuilder(URI.create(A)).method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        CyranoRedirects redirects = following(Map.of());

        assertEquals("PUT", redirects.followUp(put, new Answer(put, 302, "/o"), 0, Set.of()).method());
        assertEquals("GET", redirects.followUp(put, new Answer(put, 303, "/o"), 0, Set.of()).method());
        assertEquals("HEAD", redirects.followUp(head, new Answer(head, 303, "/o"), 0, Set.of()).method());
    }

    @Test
    void aRedirectionIsNotFollowedFromHttpsToHttp() throws IOException {
        assertNull(followUp(following(Map.of()), "https://a.example/p", 302, "http://a.example/q", Set.of()));
    }

    @Test
    void aRedirectionFromHttpToHttpsIsFollowed() throws IOException {
        assertEquals(URI.create("https://a.example/q"),
                followUp(following(Map.of()), "http://a.example/p", 302, "https://a.example/q", Set.of()).uri());
    }

    @Test
    void aRedirectionThatIsNotAnAddressOfTheWebIsTheAnswer() throws IOException {
        CyranoRedirects redirects = following(Map.of());

        assertNull(followUp(redirects, A, 302, "ftp://a.example/q", Set.of()));
        assertNull(followUp(redirects, A, 302, "http://a b/q", Set.of()), "not an address");
        assertNull(followUp(redirects, A, 302, "", Set.of()));
        assertNull(followUp(redirects, A, 302, null, Set.of()));
        assertNull(followUp(redirects, A, 302, "mailto:someone@a.example", Set.of()));
    }

    @Test
    void onlyTheFiveRedirectionStatusesAreFollowed() throws IOException {
        CyranoRedirects redirects = following(Map.of());

        for (int status : new int[] {200, 300, 304, 305, 306, 404, 500}) {
            assertNull(followUp(redirects, A, status, "/o", Set.of()), "status " + status);
        }
    }

    @Test
    void aClientThatDoesNotFollowFollowsNothing() throws IOException {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();

        CyranoRedirects redirects = CyranoRedirects.of(configuration);

        assertFalse(redirects.follows());
        assertNull(followUp(redirects, A, 302, "/o", Set.of()));
        assertTrue(redirects.target(request(A), 302, HttpHeaders.of(Map.of("Location", List.of("/o")),
                (name, value) -> true)).isEmpty());
    }

    @Test
    void aSixthRedirectionIsAnError() {
        CyranoRedirects redirects = following(Map.of());
        HttpRequest sent = request(A);

        IOException failure = assertThrows(IOException.class,
                () -> redirects.followUp(sent, new Answer(sent, 302, "/o"), CyranoRedirects.MAX_HOPS, Set.of()));

        assertTrue(failure.getMessage().contains("5"), failure.getMessage());
    }

    @Test
    void theMessageOfARefusalNamesTheOriginsNotTheAddresses() {
        CyranoRedirects redirects = following(Map.of(CyranoRedirects.SAME_ORIGIN_ONLY_PROPERTY, "TRUE"));
        HttpRequest sent = request("http://user:secret@a.example/p?token=abc");

        IOException failure = assertThrows(IOException.class, () -> redirects.followUp(sent,
                new Answer(sent, 302, "http://b.example/q?token=def"), 0, Set.of()));

        assertEquals("A redirection from http://a.example:80 to http://b.example:80 is refused (client property "
                + CyranoRedirects.SAME_ORIGIN_ONLY_PROPERTY + ")", failure.getMessage());
    }

    @Test
    void theSettingsAreBooleansOrTheirText() {
        Map<String, Object> number = Map.of(CyranoRedirects.REFUSE_PRIVATE_ADDRESSES_PROPERTY, 1);
        Map<String, Object> yes = Map.of(CyranoRedirects.SAME_ORIGIN_ONLY_PROPERTY, "yes");
        assertThrows(IllegalArgumentException.class, () -> following(number));
        assertThrows(IllegalArgumentException.class, () -> following(yes));
        assertTrue(following(Map.of(CyranoRedirects.SAME_ORIGIN_ONLY_PROPERTY, " False ")).follows());
    }

    @Test
    void theSettingsAreNotReadWhenRedirectionsAreNotFollowed() {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        configuration.putProperty(CyranoRedirects.SAME_ORIGIN_ONLY_PROPERTY, "not read");

        assertFalse(CyranoRedirects.of(configuration).follows());
    }

    @Test
    void loopbackLinkLocalPrivateAndSharedAddressesAreNotPublic() throws IOException {
        for (String address : List.of("127.0.0.1", "127.8.9.10", "0.0.0.0", "10.1.2.3", "172.16.0.1",
                "172.31.255.255", "192.168.1.1", "169.254.169.254", "100.64.0.1", "100.127.255.255", "::1", "::",
                "fe80::1", "fd00::1", "fc00::1", "::ffff:10.0.0.1")) {
            assertTrue(CyranoRedirects.isNotPublic(InetAddress.getByName(address)), address);
        }
    }

    @Test
    void publicAddressesAreAllowed() throws IOException {
        for (String address : List.of("93.184.216.34", "8.8.8.8", "172.32.0.1", "172.15.0.1", "100.63.0.1",
                "100.128.0.1", "192.167.1.1", "169.253.0.1", "2606:4700:4700::1111", "2001:db8::1")) {
            assertFalse(CyranoRedirects.isNotPublic(InetAddress.getByName(address)), address);
        }
    }

    @Test
    void aLiteralAddressOfAnotherOriginIsCheckedWithItsBrackets() {
        CyranoRedirects redirects = following(Map.of(CyranoRedirects.REFUSE_PRIVATE_ADDRESSES_PROPERTY, true));
        HttpRequest sent = request(A);

        assertThrows(IOException.class, () -> redirects.followUp(sent, new Answer(sent, 302, "http://[::1]:9/x"),
                0, Set.of()));
        assertThrows(IOException.class, () -> redirects.followUp(sent, new Answer(sent, 302, "http://10.0.0.5/x"),
                0, Set.of()));
    }

    @Test
    void aHostThatDoesNotResolveIsLeftToTheConnection() throws IOException {
        CyranoRedirects redirects = following(Map.of(CyranoRedirects.REFUSE_PRIVATE_ADDRESSES_PROPERTY, true));
        HttpRequest sent = request(A);

        HttpRequest next = redirects.followUp(sent, new Answer(sent, 302, "http://no-such-host.invalid/x"), 0,
                Set.of());

        assertEquals("no-such-host.invalid", next.uri().getHost());
    }

    @Test
    void theJdkClientNeverFollowsWhateverTheClientAsksFor() {
        for (boolean follow : new boolean[] {false, true}) {
            CyranoClientConfiguration configuration = new CyranoClientConfiguration();
            configuration.setFollowRedirects(follow);
            try (CyranoHttpTransport transport = new CyranoHttpTransport(configuration)) {
                assertEquals(HttpClient.Redirect.NEVER, transport.jdkRedirectPolicy());
            }
        }
    }

    @Test
    void aStreamingCallFollowsTheRedirectionsToo() throws Exception {
        HttpServer target = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        target.createContext("/", exchange -> {
            byte[] payload = "data: x\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        target.start();
        HttpServer mover = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mover.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/e");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        mover.start();
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        configuration.setFollowRedirects(true);
        try (CyranoHttpTransport transport = new CyranoHttpTransport(configuration)) {
            HttpRequest sse = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mover.getAddress().getPort()
                    + "/start")).GET().build();

            HttpResponse<?> response = transport.sendForSse(sse, Set.of()).get(10, TimeUnit.SECONDS);

            assertEquals(200, response.statusCode());
            assertEquals("/e", response.uri().getPath());
        } finally {
            mover.stop(0);
            target.stop(0);
        }
    }

    @Test
    void cancellingTheFutureOfACallCancelsTheExchangeInProgress() throws Exception {
        HttpServer silent = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        silent.createContext("/", exchange -> {
            received.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        silent.start();
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        configuration.setFollowRedirects(true);
        try (CyranoHttpTransport transport = new CyranoHttpTransport(configuration)) {
            HttpRequest get = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + silent.getAddress().getPort()
                    + "/slow")).GET().build();
            CompletableFuture<HttpResponse<String>> call = transport.sendAsync(get, Set.of());
            assertTrue(received.await(10, TimeUnit.SECONDS));

            assertTrue(call.cancel(true));

            assertThrows(CancellationException.class, () -> call.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            silent.stop(0);
        }
    }

    @Test
    void aFailureOfTheExchangeFailsTheFutureOfACall() {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        configuration.setFollowRedirects(true);
        try (CyranoHttpTransport transport = new CyranoHttpTransport(configuration)) {
            // Nothing listens on port 1.
            HttpRequest get = HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/")).GET().build();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> transport.sendAsync(get, Set.of()).get(10, TimeUnit.SECONDS));

            assertInstanceOf(IOException.class, failure.getCause());
        }
    }
}
