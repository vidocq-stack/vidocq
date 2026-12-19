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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real servers started by {@link ChappeServerBootstrap} for the listeners of the configuration and those an
 * extension declared: the address each one bound, logged and handed back, and the fallback of a taken port.
 */
class ChappeListenerBindingTest {

    private static final String BOOTSTRAP_LOGGER = ChappeServerBootstrap.class.getName();
    /**
     * The internal key the test launcher of {@code @VidocqIntegrationTest} sets: where the default listener writes its
     * port.
     */
    private static final String PORT_FILE = "vidocq.chappe.listener.default.port-file";

    private static final byte[] HELLO =
            "GET /hello HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private ChappeServerBootstrap bootstrap;
    private LogRecords log;

    @BeforeEach
    void setUp() {
        new ChappeEngineExtension().configure(null);
        bootstrap = new ChappeServerBootstrap();
        log = new LogRecords(BOOTSTRAP_LOGGER);
    }

    @AfterEach
    void tearDown() {
        log.close();
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    /** The configuration of a test: the application's listener on a free loopback port, never 8080. */
    private static FakeExtensionContext context(String... extra) {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0"));
        for (int i = 0; i < extra.length; i += 2) {
            config.put(extra[i], extra[i + 1]);
        }
        return new FakeExtensionContext(TestConfig.of(config));
    }

    @Test
    void portZeroLogsThePortItBound() throws Exception {
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/hello", _ -> Response.ok("hi"));

        bootstrap.onStart(context());

        int port = bootstrap.boundAddresses().get(ChappeListener.DEFAULT).getPort();
        assertNotEquals(0, port);
        assertEquals(List.of("Chappe listener 'default' started on http://127.0.0.1:" + port + "/"),
                log.messages(Level.INFO));
        assertEquals("hi", get("http://127.0.0.1:" + port + "/hello").body());
    }

    /**
     * The test launcher of {@code @VidocqIntegrationTest} names a file it created empty, and reads the port from it
     * once the file holds one: the file is replaced in one move, so the launcher never reads half a port.
     */
    @Test
    void thePortFileReceivesThePortTheDefaultListenerBound(@TempDir Path dir) throws Exception {
        Path portFile = Files.createFile(dir.resolve("port"));

        bootstrap.onStart(context(PORT_FILE, portFile.toString()));

        int port = bootstrap.boundAddresses().get(ChappeListener.DEFAULT).getPort();
        assertEquals(port + "\n", Files.readString(portFile));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(List.of(portFile), files.toList(), "no temporary file left behind");
        }
        assertEquals(List.of(), log.messages(Level.WARNING));
    }

    @Test
    void aPortFileThatCannotBeWrittenIsAWarningAndTheListenerStillServes(@TempDir Path dir) throws Exception {
        Path portFile = dir.resolve("missing").resolve("port");
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/hello", _ -> Response.ok("hi"));

        bootstrap.onStart(context(PORT_FILE, portFile.toString()));

        int port = bootstrap.boundAddresses().get(ChappeListener.DEFAULT).getPort();
        List<String> warnings = log.messages(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("Chappe listener 'default': cannot write its port " + port
                + " to " + portFile + ": java.nio.file.NoSuchFileException"), warnings.get(0));
        assertFalse(Files.exists(portFile));
        assertEquals("hi", get("http://127.0.0.1:" + port + "/hello").body());
    }

    @Test
    void theDefaultListenerWritesTheNewPortItBindsOnResume(@TempDir Path dir) throws Exception {
        Path portFile = dir.resolve("port");
        bootstrap.onStart(context(PORT_FILE, portFile.toString()));
        Files.delete(portFile);

        bootstrap.suspend();
        assertFalse(Files.exists(portFile), "nothing is written while the listener is released");
        bootstrap.resume();

        int port = bootstrap.boundAddresses().get(ChappeListener.DEFAULT).getPort();
        assertEquals(port + "\n", Files.readString(portFile));
    }

    @Test
    void onlyTheDefaultListenerWritesThePortFile(@TempDir Path dir) throws Exception {
        Path portFile = dir.resolve("port");
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                ListenerOptions.DEFAULTS);

        bootstrap.onStart(context(PORT_FILE, portFile.toString()));

        assertEquals(bootstrap.boundAddresses().get(ChappeListener.DEFAULT).getPort() + "\n",
                Files.readString(portFile));
    }

    @Test
    void theBoundAddressOutlivesTheServer() {
        bootstrap.onStart(context());
        InetSocketAddress bound = bootstrap.boundAddresses().get(ChappeListener.DEFAULT);

        Server server = bootstrap.servers().get(0);
        server.stop();

        assertEquals(0, server.port(), "Chappe answers the configured port once stopped");
        assertEquals(bound, bootstrap.boundAddresses().get(ChappeListener.DEFAULT), "read once, after start");
    }

    @Test
    void extensionListenerStartsServesAndIsHandedItsAddress() throws Exception {
        AtomicReference<InetSocketAddress> handed = new AtomicReference<>();
        AtomicReference<Thread> handedOn = new AtomicReference<>();
        ChappeMountPoint mp = ChappeMountPoint.instance();
        mp.declareListener(ChappeListener.http("dev", "127.0.0.1", 0), new ListenerOptions(false, false, null,
                address -> {
                    handed.set(address);
                    handedOn.set(Thread.currentThread());
                }));
        mp.router("dev").get("/api/ping", _ -> Response.ok("dev"));

        bootstrap.onStart(context());

        InetSocketAddress address = handed.get();
        assertNotNull(address, "onBound is called once the server listens");
        assertNotEquals(0, address.getPort());
        assertEquals(bootstrap.boundAddresses().get("dev"), address);
        assertSame(Thread.currentThread(), handedOn.get(), "on the boot thread");
        assertEquals("dev", get("http://127.0.0.1:" + address.getPort() + "/api/ping").body());
        assertEquals(List.of("dev", "default"), List.copyOf(bootstrap.boundAddresses().keySet()),
                "every declared listener starts, in declaration order");
    }

    @Test
    void quietListenerLogsItsLineAtDebug() {
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                new ListenerOptions(false, true, null, null));

        bootstrap.onStart(context());

        int devPort = bootstrap.boundAddresses().get("dev").getPort();
        assertTrue(log.messages(Level.INFO).stream().noneMatch(m -> m.contains("'dev'")), log.messages().toString());
        assertEquals(List.of("Chappe listener 'dev' started on http://127.0.0.1:" + devPort + "/"),
                log.messages(Level.FINE));
    }

    @Test
    void takenPortFallsBackToAFreeOne() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 50, InetAddress.ofLiteral("127.0.0.1"))) {
            int takenPort = taken.getLocalPort();
            AtomicReference<InetSocketAddress> handed = new AtomicReference<>();
            ChappeMountPoint mp = ChappeMountPoint.instance();
            mp.declareListener(ChappeListener.http("dev", "127.0.0.1", takenPort),
                    new ListenerOptions(true, true, null, handed::set));
            mp.router("dev").get("/api/ping", _ -> Response.ok("dev"));

            bootstrap.onStart(context());

            int bound = handed.get().getPort();
            assertNotEquals(takenPort, bound);
            assertNotEquals(0, bound);
            assertEquals(List.of("Chappe listener 'dev': port " + takenPort + " is taken, listening on port "
                    + bound + " instead"), log.messages(Level.WARNING));
            assertEquals("dev", get("http://127.0.0.1:" + bound + "/api/ping").body());
        }
    }

    @Test
    void takenPortFailsTheBootWithoutTheFallback() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 50, InetAddress.ofLiteral("127.0.0.1"))) {
            ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", taken.getLocalPort()),
                    ListenerOptions.DEFAULTS);

            FakeExtensionContext context = context();
            assertThrows(RuntimeException.class, () -> bootstrap.onStart(context));
        }
    }

    @Test
    void configurationListingAnExtensionListenerFailsTheBoot() {
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                ListenerOptions.DEFAULTS);

        FakeExtensionContext context = context(
                "vidocq.chappe.listeners", "default,dev",
                "vidocq.chappe.listener.dev.port", "0");
        var ex = assertThrows(IllegalStateException.class, () -> bootstrap.onStart(context));
        assertEquals("listener 'dev' is declared by an extension (ChappeListenerBindingTest); "
                + "remove it from vidocq.chappe.listeners", ex.getMessage());
        assertTrue(bootstrap.servers().isEmpty(), "nothing started");
    }

    @Test
    void failingOnBoundIsLoggedAndTheOtherListenersStillStart() {
        List<String> calls = new ArrayList<>();
        ChappeMountPoint mp = ChappeMountPoint.instance();
        mp.declareListener(ChappeListener.http("dev", "127.0.0.1", 0), new ListenerOptions(false, false, null,
                _ -> {
                    calls.add("dev");
                    throw new IllegalStateException("boom");
                }));
        mp.declareListener(ChappeListener.http("mount-attempt", "127.0.0.1", 0), new ListenerOptions(false, false, null,
                _ -> {
                    calls.add("mount-attempt");
                    ChappeMountPoint.instance().mount("dev", "/late", _ -> Response.ok("too late"));
                }));

        bootstrap.onStart(context());

        assertEquals(List.of("dev", "mount-attempt"), calls);
        assertEquals(3, bootstrap.servers().size());
        List<String> warnings = log.messages(Level.WARNING);
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("'dev'"), warnings.get(0));
        assertTrue(warnings.get(1).contains("'mount-attempt'"), warnings.get(1));
    }

    @Test
    void gracePeriodReachesTheServer() {
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                new ListenerOptions(false, true, Duration.ofSeconds(1), null));

        bootstrap.onStart(context());

        List<Server> servers = bootstrap.servers();
        assertEquals(Duration.ofSeconds(1), servers.get(0).config().shutdownGracePeriod(), "dev");
        assertEquals(Duration.ofSeconds(30), servers.get(1).config().shutdownGracePeriod(),
                "a configured listener keeps Chappe's default");
    }

    @Test
    void everyListenerKeepsChappesLimitsByDefault() {
        bootstrap.onStart(context());

        Server server = bootstrap.servers().get(0);
        assertEquals(10_000, server.config().maxConnections());
        assertEquals(Duration.ofMinutes(5), server.config().streamIdleTimeout());
        assertEquals(1_000, server.config().maxConnectionsPerAddress());
        assertEquals(1_048_576, server.config().http2ConnectionWindow());
        assertEquals(524_288, server.config().http2StreamWindow());
    }

    @Test
    void theHttp2WindowsAreReadAndReachEveryListener() {
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                new ListenerOptions(false, true, null, null));

        bootstrap.onStart(context("vidocq.http.http2-connection-window", "4194304",
                "vidocq.http.http2-stream-window", "1048576"));

        assertEquals(2, bootstrap.servers().size());
        for (Server server : bootstrap.servers()) {
            assertEquals(4_194_304, server.config().http2ConnectionWindow());
            assertEquals(1_048_576, server.config().http2StreamWindow());
        }
    }

    @Test
    void aWindowOutOfRangeFailsTheStartWithNothingListening() {
        FakeExtensionContext tooSmall = context("vidocq.http.http2-stream-window", "65534");

        assertEquals("vidocq.http.http2-stream-window is a number of bytes from 65535 to 2147483647, got '65534'",
                assertThrows(IllegalArgumentException.class, () -> bootstrap.onStart(tooSmall)).getMessage());
        assertTrue(bootstrap.servers().isEmpty(), "nothing started");
    }

    @Test
    void aStreamWindowWiderThanTheConnectionWindowFailsTheStart() {
        FakeExtensionContext wider = context("vidocq.http.http2-connection-window", "100000");

        // the stream window keeps its default, 524288, which the connection window of 100000 cannot hold
        assertEquals("vidocq.http.http2-stream-window (524288) must not exceed vidocq.http.http2-connection-window"
                + " (100000): set both",
                assertThrows(IllegalArgumentException.class, () -> bootstrap.onStart(wider)).getMessage());
        assertTrue(bootstrap.servers().isEmpty(), "nothing started");
    }

    @Test
    void theLimitPerAddressIsReadAndReachesEveryListener() {
        bootstrap.onStart(context("vidocq.http.max-connections-per-address", "50"));

        assertEquals(50, bootstrap.servers().get(0).config().maxConnectionsPerAddress());
    }

    @Test
    void aTrustedProxyIsExemptFromTheLimitPerAddress() throws Exception {
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/hello", _ -> Response.ok("hi"));

        bootstrap.onStart(context(
                "vidocq.http.proxy.trusted", "127.0.0.1", "vidocq.http.max-connections-per-address", "1"));

        assertEquals(1, bootstrap.servers().get(0).config().maxConnectionsPerAddress());
        assertEquals("HTTP/1.1 200", secondConnectionAnswer(bootstrap.servers().get(0).port()),
                "the proxy's address carries every client: it is not limited");
    }

    @Test
    void behindTrustedProxiesEveryOtherClientKeepsItsLimit() throws Exception {
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/hello", _ -> Response.ok("hi"));

        bootstrap.onStart(context(
                "vidocq.http.proxy.trusted", "10.0.0.0/8", "vidocq.http.max-connections-per-address", "1"));

        assertEquals("closed", secondConnectionAnswer(bootstrap.servers().get(0).port()),
                "a client that is not a trusted proxy keeps its limit");
    }

    /**
     * Holds one connection to {@code port} and sends a request on a second one: the status line of its answer,
     * {@code closed} when the server closed it, {@code timed out} when nothing came.
     */
    private static String secondConnectionAnswer(int port) throws IOException {
        try (var first = new Socket(InetAddress.getLoopbackAddress(), port);
                var second = new Socket(InetAddress.getLoopbackAddress(), port)) {
            first.getOutputStream().write(HELLO);
            first.setSoTimeout(5_000);
            assertEquals("HTTP/1.1 200", statusLine(first.getInputStream()), "the first connection is served");
            second.setSoTimeout(5_000);
            try {
                second.getOutputStream().write(HELLO);
                String line = statusLine(second.getInputStream());
                return line.isEmpty() ? "closed" : line;
            } catch (SocketTimeoutException _) {
                return "timed out";
            } catch (IOException _) {
                return "closed"; // a reset
            }
        }
    }

    /** The start of the status line ({@code HTTP/1.1 200}); empty at the end of the stream. */
    private static String statusLine(InputStream in) throws IOException {
        var line = new StringBuilder();
        int b;
        while (line.length() < 12 && (b = in.read()) != -1) line.append((char) b);
        return line.toString();
    }

    @Test
    void theLimitsOfTheConfigurationReachEveryListener() {
        ChappeMountPoint.instance().declareListener(ChappeListener.http("dev", "127.0.0.1", 0),
                new ListenerOptions(false, true, null, null));

        bootstrap.onStart(context(
                "vidocq.http.max-connections", "-1", "vidocq.http.stream-idle-timeout", "PT30M"));

        for (Server server : bootstrap.servers()) {
            assertEquals(-1, server.config().maxConnections());
            assertEquals(Duration.ofMinutes(30), server.config().streamIdleTimeout());
        }
        assertEquals(2, bootstrap.servers().size());
    }

    @Test
    void aLimitThatDoesNotParseFailsTheStartWithNothingListening() {
        FakeExtensionContext zero = context("vidocq.http.max-connections", "0");

        assertEquals("vidocq.http.max-connections is a positive number of connections, or -1 for no limit, got '0'",
                assertThrows(IllegalArgumentException.class, () -> bootstrap.onStart(zero)).getMessage());
        assertTrue(bootstrap.servers().isEmpty(), "nothing started");
    }

    @Test
    void theLimitsRefuseWhatDoesNotParse() {
        var notANumber = TestConfig.of(Map.of("vidocq.http.max-connections", "many"));
        var belowMinusOne = TestConfig.of(Map.of("vidocq.http.max-connections", "-2"));
        var perAddressZero = TestConfig.of(Map.of("vidocq.http.max-connections-per-address", "0"));
        var perAddressNotANumber = TestConfig.of(Map.of("vidocq.http.max-connections-per-address", "few"));
        var notADuration = TestConfig.of(Map.of("vidocq.http.stream-idle-timeout", "5 minutes"));

        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notANumber));
        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(belowMinusOne));
        assertEquals("vidocq.http.max-connections-per-address is a positive number of connections, or -1 for no"
                + " limit, got '0'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(perAddressZero)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(perAddressNotANumber));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notADuration)).getMessage()
                .startsWith("vidocq.http.stream-idle-timeout is an ISO-8601 duration"));
        assertEquals(new ServerLimits(20, Duration.ZERO, -1, 1_048_576, 524_288), ServerLimits.from(TestConfig.of(Map.of(
                "vidocq.http.max-connections", " 20 ", "vidocq.http.stream-idle-timeout", "PT0S",
                "vidocq.http.max-connections-per-address", "-1"))));
    }

    @Test
    void theWindowsRefuseWhatDoesNotParse() {
        var notANumber = TestConfig.of(Map.of("vidocq.http.http2-connection-window", "1MiB"));
        var negative = TestConfig.of(Map.of("vidocq.http.http2-stream-window", "-1"));
        var tooLarge = TestConfig.of(Map.of("vidocq.http.http2-connection-window", "2147483648"));

        assertEquals("vidocq.http.http2-connection-window is a number of bytes from 65535 to 2147483647, got '1MiB'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notANumber)).getMessage());
        assertEquals("vidocq.http.http2-stream-window is a number of bytes from 65535 to 2147483647, got '-1'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(negative)).getMessage());
        assertEquals("vidocq.http.http2-connection-window is a number of bytes from 65535 to 2147483647, got"
                + " '2147483648'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(tooLarge)).getMessage());
        assertEquals(new ServerLimits(10_000, Duration.ofMinutes(5), 1_000, 65_535, 65_535),
                ServerLimits.from(TestConfig.of(Map.of(
                        "vidocq.http.http2-connection-window", "65535", "vidocq.http.http2-stream-window", "65535"))));
    }

    private static HttpResponse<String> get(String url) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
