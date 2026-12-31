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
package io.vidocq.microprofile.humboldt.runtime;

import io.vidocq.microprofile.humboldt.sdk.log.bridge.HumboldtJulHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With every signal on OTLP and the log records of the application bridged, a collector that is down receives, once it
 * is back, the records of the application and not those of the failed exports (BUG-20261205-65).
 */
class CollectorDownTest {

    private static final Logger APPLICATION_LOG = Logger.getLogger("com.example.shop");
    private static final Pattern BODY = Pattern.compile("\"body\":\\{\"stringValue\":\"([^\"]*)\"");

    private final List<String> acceptedLogRecords = new CopyOnWriteArrayList<>();
    private volatile boolean down = true;
    private ServerSocket server;

    /** Minimal HTTP/1.1 collector on java.base sockets: 503 while {@link #down}, then 200. */
    @BeforeEach
    void startCollector() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> serve(socket));
                } catch (IOException _) {
                    return;
                }
            }
        });
    }

    private void serve(Socket socket) {
        try (socket; InputStream in = new BufferedInputStream(socket.getInputStream());
             OutputStream out = socket.getOutputStream()) {
            String request = readLine(in);
            while (!request.isEmpty()) {
                int length = 0;
                for (String header = readLine(in); !header.isEmpty(); header = readLine(in)) {
                    String lower = header.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("content-length:")) {
                        length = Integer.parseInt(lower.substring("content-length:".length()).trim());
                    }
                }
                String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                boolean refused = down;
                if (!refused) {
                    BODY.matcher(body).results().forEach(found -> acceptedLogRecords.add(found.group(1)));
                }
                String status = refused ? "503 Service Unavailable" : "200 OK";
                out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                request = readLine(in);
            }
        } catch (IOException _) {
            // the client went away
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b = in.read(); b != -1 && b != '\n'; b = in.read()) {
            line.write(b);
        }
        return line.toString(StandardCharsets.US_ASCII).stripTrailing();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        Logger root = Logger.getLogger("");
        for (Handler handler : root.getHandlers()) {
            if (handler instanceof HumboldtJulHandler) root.removeHandler(handler);
        }
    }

    @Test
    void only_the_records_of_the_application_reach_the_collector_once_it_is_back() {
        Map<String, String> env = Map.of(
                "OTEL_SDK_DISABLED", "false",
                "OTEL_EXPORTER_OTLP_PROTOCOL", "http/json",
                "OTEL_METRIC_EXPORT_INTERVAL", "3600000",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:" + server.getLocalPort());
        try (AutoConfiguredHumboldt humboldt = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            humboldt.getTracerProvider().get("shop").spanBuilder("order").startSpan().end();
            APPLICATION_LOG.info("order 1");
            assertTrue(humboldt.flush().join(60, TimeUnit.SECONDS).isDone());

            APPLICATION_LOG.info("order 2");
            down = false;
            assertTrue(humboldt.flush().join(60, TimeUnit.SECONDS).isSuccess());
            assertTrue(humboldt.flush().join(60, TimeUnit.SECONDS).isSuccess());
            assertTrue(humboldt.flush().join(60, TimeUnit.SECONDS).isSuccess());
        }

        assertEquals(List.of("order 2"), acceptedLogRecords);
    }
}
