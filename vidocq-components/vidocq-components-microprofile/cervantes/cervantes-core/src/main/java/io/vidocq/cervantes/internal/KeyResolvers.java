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
package io.vidocq.cervantes.internal;

import io.vidocq.cervantes.api.JwtValidationException;
import io.vidocq.cervantes.api.KeyResolver;
import io.vidocq.cervantes.api.SignatureAlgorithm;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Public factory of {@link KeyResolver} from the MicroProfile JWT configuration
 * ({@code mp.jwt.verify.publickey} / {@code mp.jwt.verify.publickey.location}). Stable facade for integrations
 * (CDI, JAX-RS): keeps {@code JwksSource}/{@code JwkParser} internal to the core package.
 */
public final class KeyResolvers {

    private KeyResolvers() {}

    /**
     * Inline public key from {@code mp.jwt.verify.publickey}.
     * Accepts: PEM (PKIX), JWK JSON ({...}), JWK Set JSON ({"keys":[...]}), or base64-encoded JWK/JWKS.
     * MP JWT spec §9.2.1: the value can be a PEM key, base64 X.509, JWK or JWKS.
     */
    public static KeyResolver fromInlinePem(String value, Optional<SignatureAlgorithm.Family> family) throws JwtValidationException {
        String trimmed = value.trim();
        if (trimmed.startsWith("{")) {
            //JWK or JWKS JSON inline — route to JwksKeyResolver with a static byte supplier
            byte[] bytes = trimmed.getBytes(StandardCharsets.UTF_8);
            return new JwksKeyResolver(() -> bytes);
        }
        // Try base64 decode: if the decoded content is JSON (starts with '{'), treat as JWK/JWKS
        if (!trimmed.startsWith("-----")) {
            try {
                byte[] decoded = Base64.getDecoder().decode(trimmed.replaceAll("\\s", ""));
                String decodedStr = new String(decoded, StandardCharsets.UTF_8).trim();
                if (decodedStr.startsWith("{")) {
                    byte[] bytes = decodedStr.getBytes(StandardCharsets.UTF_8);
                    return new JwksKeyResolver(() -> bytes);
                }
            } catch (IllegalArgumentException _) {
                //Not valid base64 — fall through to PEM parsing
            }
        }
        return new ConfiguredKeyResolver(parsePem(trimmed, family));
    }

    /**
     * From {@code mp.jwt.verify.publickey.location}: HTTP(S) URL → remote JWKS or PEM (lazy,
     * format detected at first access); JSON file ({}) → local JWKS; otherwise PEM.
     *
     * <p>For HTTP(S) URLs, loading is <em>lazy</em> so that the CDI producer
     * can be built before the server exposing the key is ready. The format (JWKS JSON
     * or PEM) is detected at the first key resolution. The URL is re-read at
     * detection time to capture rewrites performed by the TCK harness after
     * server startup ({@code mp.jwt.verify.publickey.location} can be updated in
     * system properties between the construction of the solver and the first request).</p>
     */
    public static KeyResolver fromLocation(String location, Optional<SignatureAlgorithm.Family> family) throws JwtValidationException {
        if (location.startsWith("http://") || location.startsWith("https://")) {
            // Lazy auto-detect resolver: URL is re-read from system properties at detection time
            // to capture port rewrites applied after server startup (TCK harness pattern). The transport is
            // checked now, so a refused location fails the start instead of every validation (CERV-012).
            JwksSource.checkTransport(URI.create(location), location);
            return new LazyHttpKeyResolver(location, family);
        }
        byte[] bytes = JwksSource.fromLocation(location).fetch();
        String content = new String(bytes, StandardCharsets.UTF_8).trim();
        if (content.startsWith("{")) {
            return new JwksKeyResolver(() -> bytes);
        }
        return new ConfiguredKeyResolver(parsePem(content, family));
    }

    /**
     * Lazy solver for HTTP(S) URLs: self-detect JWKS JSON or PEM at first access.
     * Memoizes the delegate resolver after detection to avoid fetching again.
     *
     * <p>The location is re-read through the property system at each new detection (i.e. when the
     * delegate is null) to capture rewrites performed by the harness after boot.</p>
     */
    private static final class LazyHttpKeyResolver implements KeyResolver {

        /** The config key that holds the actual current URL (may change after rewrite). */
        private final String initialLocation;
        private final Optional<SignatureAlgorithm.Family> family;
        /** How long a failed detection is refused before the next attempt. */
        private static final long BACKOFF_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);

        /** Initialized on first resolve(). */
        private final AtomicReference<KeyResolver> delegate = new AtomicReference<>();
        /** Single-flight of the detection: one request fetches, the others wait for its outcome. */
        private final ReentrantLock lock = new ReentrantLock();
        private long failedAtNanos;
        private boolean failed;
        private JwtValidationException failure;

        LazyHttpKeyResolver(String initialLocation, Optional<SignatureAlgorithm.Family> family) {
            this.initialLocation = initialLocation;
            this.family = family;
        }

        @Override
        public Optional<PublicKey> resolve(String kid, SignatureAlgorithm algorithm) throws JwtValidationException {
            KeyResolver r = delegate.get();
            if (r == null) {
                r = detectOnce();
            }
            return r.resolve(kid, algorithm);
        }

        /** One detection at a time, and none within the backoff that follows a failure (the issuer may be down). */
        private KeyResolver detectOnce() throws JwtValidationException {
            lock.lock();
            try {
                KeyResolver r = delegate.get();
                if (r != null) {
                    return r;
                }
                if (failed && System.nanoTime() - failedAtNanos < BACKOFF_NANOS) {
                    throw new JwtValidationException("JWKS unavailable: the last fetch failed, next attempt in at"
                            + " most 15 seconds", failure);
                }
                try {
                    r = detect();
                } catch (JwtValidationException e) {
                    failed = true;
                    failedAtNanos = System.nanoTime();
                    failure = e;
                    throw e;
                }
                failed = false;
                failure = null;
                delegate.set(r);
                return r;
            } finally {
                lock.unlock();
            }
        }

        private KeyResolver detect() throws JwtValidationException {
            // Re-read location from system property at detection time to capture post-startup rewrites.
            String location = System.getProperty("mp.jwt.verify.publickey.location", initialLocation);
            JwksSource source = JwksSource.fromLocation(location);
            byte[] bytes = source.fetch();
            String content = new String(bytes, StandardCharsets.UTF_8).trim();
            if (content.startsWith("{")) {
                //JWKS JSON: the resolver reads the source again for each refresh (supports key rotation), and
                //starts from the document just fetched.
                JwksKeyResolver resolver = new JwksKeyResolver(source);
                resolver.seed(bytes);
                return resolver;
            }
            // PEM served over HTTP
            return new ConfiguredKeyResolver(parsePem(content, family));
        }
    }

    private static PublicKey parsePem(String pem, Optional<SignatureAlgorithm.Family> family) throws JwtValidationException {
        return family.isPresent() ? PemKeys.fromPem(pem, family.get()) : PemKeys.fromPem(pem);
    }
}
