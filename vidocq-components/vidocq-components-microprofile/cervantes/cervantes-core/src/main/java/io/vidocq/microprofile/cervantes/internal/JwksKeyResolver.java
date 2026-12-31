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
import io.vidocq.microprofile.cervantes.api.KeyResolver;
import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;

import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@link KeyResolver} backed by a remote or local JWK Set, with caching and refresh.
 *
 * <p>Resolution by {@code kid}. The set is cached and refreshed: (1) periodically when
 * the snapshot is older than {@code refreshInterval}, and (2) on demand when an unknown {@code kid}
 * is presented (key rotation) — bounded by {@code minRefreshInterval} to avoid a thundering herd
 * on non-existent {@code kid}s. A refresh failure when a snapshot already exists is
 * tolerated (the old one is kept); only the failure of the very first load is propagated.</p>
 *
 * <p>Concurrency: {@link ReentrantLock} (virtual-thread friendly, no pinning unlike
 * {@code synchronized}) around the refresh, with double-checking; the snapshot is
 * published atomically via {@link AtomicReference}. When a snapshot exists, one request refreshes and the others
 * keep serving it ({@code tryLock}, never a wait), so a slow endpoint never queues the validations. After a failed
 * fetch no request retries before {@code minRefreshInterval} has passed: the old snapshot serves meanwhile, and the
 * requests of a first load that failed are refused at once. A request that refreshes can be refused a key that was
 * just rotated until the fetch ends (at most the source deadline).</p>
 */
public final class JwksKeyResolver implements KeyResolver {

    private record Snapshot(Jwks jwks, Instant fetchedAt) {}

    private final JwksSource source;
    private final Duration refreshInterval;
    private final Duration minRefreshInterval;
    private final Clock clock;

    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicReference<Failure> lastFailure =
            new java.util.concurrent.atomic.AtomicReference<>();

    public JwksKeyResolver(JwksSource source) {
        this(source, Duration.ofMinutes(5), Duration.ofSeconds(15), Clock.systemUTC());
    }

    public JwksKeyResolver(JwksSource source, Duration refreshInterval, Duration minRefreshInterval, Clock clock) {
        this.source = Objects.requireNonNull(source, "source");
        this.refreshInterval = Objects.requireNonNull(refreshInterval, "refreshInterval");
        this.minRefreshInterval = Objects.requireNonNull(minRefreshInterval, "minRefreshInterval");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Optional<PublicKey> resolve(String kid, SignatureAlgorithm algorithm) throws JwtValidationException {
        Snapshot current = snapshot.get();
        if (current == null) {
            current = refresh(null); //first load: failure spreads
        } else if (age(current).compareTo(refreshInterval) >= 0) {
            current = tryRefresh(current); //TTL exceeded: best effort
        }

        PublicKey key = lookup(current.jwks(), kid);
        if (key == null && kid != null && age(current).compareTo(minRefreshInterval) >= 0) {
            current = tryRefresh(current); //unknown kid → possible rotation
            key = lookup(current.jwks(), kid);
        }
        return Optional.ofNullable(key);
    }

    private PublicKey lookup(Jwks jwks, String kid) {
        if (kid != null) {
            return jwks.byKid().get(kid);
        }
        //Token without kid: allowed only if the set contains only one key.
        return jwks.all().size() == 1 ? jwks.all().get(0) : null;
    }

    /**
     * Best-effort refresh of a snapshot that exists: never waits. During the backoff that follows a failed fetch, or
     * while another request is already fetching, the current snapshot serves.
     */
    private Snapshot tryRefresh(Snapshot stale) {
        if (inBackoff()) {
            return snapshot.get();
        }
        if (!lock.tryLock()) {
            return snapshot.get(); //another request is fetching: serve the keys we have
        }
        try {
            return refreshLocked(stale);
        } catch (JwtValidationException _) {
            return snapshot.get(); //keeps the existing snapshot in case of transient network failure
        } finally {
            lock.unlock();
        }
    }

    /** First load: nothing to serve, so the request waits for the single fetch, which the source bounds in time. */
    private Snapshot refresh(Snapshot stale) throws JwtValidationException {
        lock.lock();
        try {
            return refreshLocked(stale);
        } finally {
            lock.unlock();
        }
    }

    // Identity on purpose: a snapshot other than the very stale one means another thread has refreshed.
    @SuppressWarnings("ReferenceEquality")
    private Snapshot refreshLocked(Snapshot stale) throws JwtValidationException {
        Snapshot current = snapshot.get();
        //Another thread may have refreshed while waiting for the lock.
        if (current != null && current != stale && age(current).compareTo(minRefreshInterval) < 0) {
            return current;
        }
        if (inBackoff()) { //re-checked under the lock: a failure may have been recorded since the caller looked
            throw new JwtValidationException("JWKS unavailable: the last fetch failed, next attempt in at most "
                    + minRefreshInterval, lastFailure.get().cause());
        }
        try {
            Jwks jwks = JwkParser.parse(source.fetch());
            Snapshot fresh = new Snapshot(jwks, clock.instant());
            snapshot.set(fresh);
            lastFailure.set(null);
            return fresh;
        } catch (JwtValidationException e) {
            lastFailure.set(new Failure(clock.instant(), e));
            throw e;
        }
    }

    /** Whether a fetch failed less than {@code minRefreshInterval} ago: no request retries it until then. */
    private boolean inBackoff() {
        Failure failure = lastFailure.get();
        if (failure == null) {
            return false;
        }
        Duration elapsed = Duration.between(failure.at(), clock.instant());
        //A clock that stepped backwards must not stretch the backoff by the size of the jump.
        return !elapsed.isNegative() && elapsed.compareTo(minRefreshInterval) < 0;
    }

    /** The last failed fetch, kept as one immutable value so its time and cause are read together. */
    private record Failure(Instant at, JwtValidationException cause) {}

    private Duration age(Snapshot s) {
        Duration age = Duration.between(s.fetchedAt(), clock.instant());
        //A clock that stepped backwards makes the snapshot look younger than it is: treat it as stale.
        return age.isNegative() ? refreshInterval.plus(minRefreshInterval) : age;
    }

    /**
     * Seeds the first snapshot with a document already fetched (the format detection of a lazy HTTP location), so the
     * first request does not fetch it again. Ignored once a snapshot exists.
     */
    void seed(byte[] document) throws JwtValidationException {
        Jwks jwks = JwkParser.parse(document);
        snapshot.compareAndSet(null, new Snapshot(jwks, clock.instant()));
    }
}
