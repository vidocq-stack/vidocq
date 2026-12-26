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
package io.vidocq.runtime.soak.driver;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One virtual user of the reference application. Each step is one request, or one life of a pet (create, read,
 * update, delete), so the database keeps its size. The client is replaced every {@value #STEPS_PER_CONNECTION} steps,
 * so connections are opened and closed all along the run.
 */
final class User implements Runnable {

    private static final int STEPS_PER_CONNECTION = 500;

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");

    private static final byte[] PAYLOAD = "soak".repeat(16 * 1024).getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private final URI target;
    private final HttpClient.Version version;
    private final Duration think;
    private final Window window;
    private final long end;
    private final SSLContext tls;
    private final SecureRandom random = new SecureRandom();
    private HttpClient client;

    User(URI target, HttpClient.Version version, SSLContext tls, Duration think, Window window, long endNanos) {
        this.target = target;
        this.version = version;
        this.tls = tls;
        this.think = think;
        this.window = window;
        this.end = endNanos;
    }

    @Override
    public void run() {
        try {
            int steps = 0;
            client = newClient();
            while (System.nanoTime() < end && !Thread.currentThread().isInterrupted()) {
                if (++steps % STEPS_PER_CONNECTION == 0) {
                    client.close();
                    client = newClient();
                }
                step(random.nextInt(100));
                Thread.sleep(think);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // This user is gone: the run no longer carries the load it claims to.
            window.failed("a user stopped: " + e);
        } finally {
            if (client != null) {
                client.close();
            }
        }
    }

    private HttpClient newClient() {
        HttpClient.Builder builder = HttpClient.newBuilder().version(version).connectTimeout(TIMEOUT);
        if (tls != null) {
            builder.sslContext(tls);
        }
        return builder.build();
    }

    private void step(int draw) throws InterruptedException {
        if (draw < 18) {
            expect(get("/api/pets"), 200);
        } else if (draw < 36) {
            expect(get("/api/pets/" + (1 + draw % 3)), 200);
        } else if (draw < 41) {
            expect(get("/api/pets/count"), 200);
        } else if (draw < 56) {
            lifeOfAPet();
        } else if (draw < 59) {
            expect(get("/api/pets/999999999"), 404);
        } else if (draw < 74) {
            expect(get("/soak/pets"), 200);
        } else if (draw < 84) {
            expect(get("/status.jsp?q=" + draw), 200);
        } else if (draw < 94) {
            expect(get("/index.html"), 200);
        } else {
            echo();
        }
    }

    private void lifeOfAPet() throws InterruptedException {
        String created = expect(json("/api/pets").POST(body("new")), 201);
        if (created == null) {
            return;
        }
        Matcher id = ID.matcher(created);
        if (!id.find()) {
            window.failed("POST /api/pets: no id in " + created);
            return;
        }
        String path = "/api/pets/" + id.group(1);
        expect(get(path), 200);
        expect(json(path).PUT(body("renamed")), 200);
        expect(request(path).DELETE(), 204);
    }

    private static HttpRequest.BodyPublisher body(String name) {
        return HttpRequest.BodyPublishers.ofString("{\"name\":\"" + name
                + "\",\"category\":\"Dog\",\"status\":\"available\",\"price\":10.5,\"tags\":[\"friendly\"]}");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(target.resolve(path)).timeout(TIMEOUT);
    }

    private HttpRequest.Builder get(String path) {
        return request(path).GET();
    }

    private HttpRequest.Builder json(String path) {
        return request(path).header("Content-Type", "application/json");
    }

    private void echo() throws InterruptedException {
        HttpRequest request = request("/soak/echo")
                .POST(HttpRequest.BodyPublishers.ofByteArray(PAYLOAD)).build();
        long start = System.nanoTime();
        try {
            HttpResponse<byte[]> response = Exchange.send(client, request, HttpResponse.BodyHandlers.ofByteArray(), TIMEOUT);
            if (response.statusCode() != 200 || response.body().length != PAYLOAD.length) {
                window.failed("POST /soak/echo: " + response.statusCode() + ", " + response.body().length + " bytes");
            } else {
                window.answered(System.nanoTime() - start);
            }
        } catch (IOException e) {
            window.failed("POST /soak/echo: " + e);
        }
    }

    /** Sends the request and counts it; its body when the status is {@code status}, else {@code null}. */
    private String expect(HttpRequest.Builder builder, int status) throws InterruptedException {
        HttpRequest request = builder.build();
        String what = request.method() + " " + request.uri().getPath();
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = Exchange.send(client, request, HttpResponse.BodyHandlers.ofString(), TIMEOUT);
            if (response.statusCode() != status || response.version() != version) {
                window.failed(what + " over " + response.version() + ", " + version + " asked: " + response.statusCode());
                return null;
            }
            window.answered(System.nanoTime() - start);
            return response.body();
        } catch (IOException e) {
            window.failed(what + ": " + e);
            return null;
        }
    }
}
