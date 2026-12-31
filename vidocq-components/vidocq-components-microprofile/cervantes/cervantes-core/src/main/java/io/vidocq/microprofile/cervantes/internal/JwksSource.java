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
package io.vidocq.microprofile.cervantes.internal;

import io.vidocq.microprofile.cervantes.api.JwtValidationException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Source of the bytes of a JWK Set document ({@code mp.jwt.verify.publickey.location}). Abstracts
 * the origin (HTTP or file) for {@link JwksKeyResolver}.
 */
@FunctionalInterface
interface JwksSource {

    /** @return the raw JWKS content; throws if the source is unreachable or unreadable. */
    byte[] fetch() throws JwtValidationException;

    /**
     * Built a source from a rental (MP JWT spec §9.2.2):
     * <ul>
     * <li>{@code http(s)://…} → HTTP (HttpClient JDK, virtual threads)</li>
     * <li>{@code /…} → classpath resource (Thread classloader or system classloader)</li>
     * <li>{@code file:…} → file path with URI</li> schema
     * <li>Sinon → classpath resource (relative path) then system file</li>
     * </ul>
     */
    static JwksSource fromLocation(String location, HttpClient httpClient, Duration timeout) throws JwtValidationException {
        if (location.startsWith("http://") || location.startsWith("https://")) {
            URI uri = URI.create(location);
            checkTransport(uri, location);
            return new Http(uri, httpClient, timeout);
        }
        if (location.startsWith("file:")) {
            return new File(Path.of(URI.create(location)));
        }
        // Classpath resource: starts with "/" or relative path
        //MP JWT spec §9.2.2: location is treated as a classpath resource first
        String classpathPath = location.startsWith("/") ? location : "/" + location; // NOSONAR java:S1075 - a classpath resource name is separated by "/" on every platform
        java.net.URL url = JwksSource.class.getResource(classpathPath);
        if (url == null) {
            url = Thread.currentThread().getContextClassLoader().getResource(
                    location.startsWith("/") ? location.substring(1) : location);
        }
        if (url != null) {
            final java.net.URL finalUrl = url;
            return () -> {
                try {
                    return finalUrl.openStream().readAllBytes();
                } catch (java.io.IOException e) {
                    throw new JwtValidationException("Classpath resource unreadable: " + location, e);
                }
            };
        }
        // Fallback to filesystem
        return new File(Path.of(location));
    }

    /** Variant with a default {@link HttpClient} (5 s connect timeout). */
    static JwksSource fromLocation(String location) throws JwtValidationException {
        return fromLocation(
                location,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                Duration.ofSeconds(5));
    }

    /** The system property that lets a JWKS location use cleartext {@code http://} to a non-loopback host. */
    String ALLOW_HTTP = "io.vidocq.cervantes.jwks.allowHttp";

    /**
     * Refuses a cleartext {@code http://} location to a non-loopback host, without any network access but a DNS
     * lookup of a host name: a MITM could serve attacker keys (security audit F-05). Loopback stays allowed for
     * development, and {@value #ALLOW_HTTP}{@code =true} allows the rest.
     */
    static void checkTransport(URI uri, String location) throws JwtValidationException {
        if ("http".equalsIgnoreCase(uri.getScheme()) && !isLoopbackHost(uri.getHost())
                && !Boolean.getBoolean(ALLOW_HTTP)) {
            throw new JwtValidationException("JWKS location over cleartext http:// to a non-loopback host is refused"
                    + " (a MITM could serve attacker keys); use https:// or set"
                    + " -D" + ALLOW_HTTP + "=true: " + location);
        }
    }

    /** Whether the host of a URI is loopback (literal IP or {@code localhost}), without a DNS lookup for literals. */
    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        if (h.equals("localhost") || h.equals("::1") || h.equals("[::1]") || h.startsWith("127.")) {
            return true;
        }
        try {
            return java.net.InetAddress.getByName(host).isLoopbackAddress();
        } catch (java.net.UnknownHostException _) {
            return false;
        }
    }

    /** HTTP source: a blocking GET on a virtual thread (no pinning). */
    final class Http implements JwksSource {
        /** Security audit F-05: a hostile or compromised JWKS endpoint must not exhaust memory. */
        private static final int MAX_JWKS_BYTES = 1024 * 1024; // 1 MiB

        private final URI uri;
        private final HttpClient client;
        private final Duration timeout;

        Http(URI uri, HttpClient client, Duration timeout) {
            this.uri = uri;
            this.client = client;
            this.timeout = timeout;
        }

        @Override
        public byte[] fetch() throws JwtValidationException {
            //HttpRequest.timeout bounds the connection and the headers only: the deadline covers the body too.
            //The fetch runs on its own virtual thread, abandoned (interrupted) on timeout: an executor's close()
            //would wait for a task that ignores the interrupt (a blocking DNS lookup), and the deadline would be
            //only as good as that task.
            java.util.concurrent.FutureTask<byte[]> task = new java.util.concurrent.FutureTask<>(this::fetchUnbounded);
            Thread.ofVirtual().name("jwks-fetch").start(task);
            try {
                return task.get(timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                throw new JwtValidationException("JWKS fetch timed out after " + timeout + " from " + uri, e);
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof JwtValidationException jve) {
                    throw jve;
                }
                throw new JwtValidationException("JWKS fetch failed from " + uri, e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JwtValidationException("JWKS fetch interrupted", e);
            } finally {
                task.cancel(true); //no-op once done; interrupts a read in progress and closes its connection
            }
        }

        private byte[] fetchUnbounded() throws JwtValidationException {
            try {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(timeout)
                        .header("Accept", "application/json, text/plain, */*")
                        .GET()
                        .build();
                HttpResponse<java.io.InputStream> response =
                        client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (java.io.InputStream body = response.body()) {
                    if (response.statusCode() / 100 != 2) {
                        throw new JwtValidationException(
                                "JWKS fetch returned HTTP " + response.statusCode() + " from " + uri);
                    }
                    byte[] bytes = body.readNBytes(MAX_JWKS_BYTES + 1);
                    if (bytes.length > MAX_JWKS_BYTES) {
                        throw new JwtValidationException("JWKS document from " + uri + " exceeds the 1 MiB limit");
                    }
                    return bytes;
                }
            } catch (IOException e) {
                throw new JwtValidationException("JWKS fetch failed from " + uri, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JwtValidationException("JWKS fetch interrupted", e);
            }
        }
    }

    /** File source. */
    final class File implements JwksSource {
        private final Path path;

        File(Path path) {
            this.path = path;
        }

        @Override
        public byte[] fetch() throws JwtValidationException {
            try {
                return Files.readAllBytes(path);
            } catch (IOException e) {
                throw new JwtValidationException("JWKS file unreadable: " + path, e);
            }
        }
    }
}
