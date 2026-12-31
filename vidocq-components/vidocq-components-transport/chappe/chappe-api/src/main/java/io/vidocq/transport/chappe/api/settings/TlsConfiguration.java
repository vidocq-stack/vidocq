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
package io.vidocq.transport.chappe.api.settings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.ClientAuth;

/**
 * The TLS listeners of the configuration: the {@value ListenerSettings#HTTPS} listener of {@code https.*} and
 * {@code tls.*}, and each listener of {@code listeners} that has key material of its own under
 * {@code listener.<name>.tls.*}. {@link TlsMaterial} reads the keys of either prefix.
 *
 * <p>The {@value ListenerSettings#HTTPS} listener exists when the configuration gives the server's key material,
 * {@value #CERT} and {@value #KEY}, or {@value #KEY_STORE}. Every other key of the two namespaces needs that
 * material: set alone, it fails the start rather than doing nothing. The same holds under the prefix of a named
 * listener.
 */
final class TlsConfiguration {

    static final String HTTPS_PREFIX = "https.";
    static final String TLS_PREFIX = "tls.";
    static final String HTTPS_PORT = "https.port";
    static final String HTTPS_HOST = "https.host";
    static final String CERT = TLS_PREFIX + TlsMaterial.CERT;
    static final String KEY = TLS_PREFIX + TlsMaterial.KEY;
    static final String KEY_STORE = TLS_PREFIX + TlsMaterial.KEY_STORE;
    /** What the keys of a listener of {@code listeners} start with, its name next. */
    static final String LISTENER_PREFIX = "listener.";

    static final String INSECURE_REQUESTS = InsecureRequests.KEY;
    /** The HSTS keys of the {@value ListenerSettings#HTTPS} listener ({@link Hsts}). */
    static final String HSTS_PREFIX = HTTPS_PREFIX + "hsts.";

    /** The keys of {@value #HTTPS_PREFIX}, without it; {@link Hsts} checks its own. */
    private static final List<String> HTTPS_KEYS = List.of("port", "host", "hsts.*");
    /** The keys of {@value #HTTPS_PREFIX} that place the listener, read by name: a variable may hold them. */
    private static final List<String> HTTPS_LISTENER_KEYS = List.of("port", "host");

    /** The port of the HTTPS listener when {@value #HTTPS_PORT} is not set. */
    static final int DEFAULT_PORT = 8443;

    /**
     * The HTTPS listener to start.
     *
     * @param host        the address it binds
     * @param port        its port, {@code 0} for a free one
     * @param sslContext  the server's key material, and the trust material that checks a client certificate
     * @param clientAuth  whether a client is asked for a certificate
     * @param httpEnabled {@code false} when {@value #INSECURE_REQUESTS} is {@code disabled}: no plain HTTP listener;
     *                    {@code true} for {@code redirect} too, whose plain listener only redirects
     *                    ({@link InsecureRequests})
     * @param hsts        the {@code Strict-Transport-Security} header it adds to every response, {@code null} for none
     */
    record Https(String host, int port, SSLContext sslContext, ClientAuth clientAuth, boolean httpEnabled, Hsts hsts) {}

    /** A listener of {@code listeners}, where it binds: its TLS keys are those of its name. */
    record Placed(String name, String host, int port) {}

    private TlsConfiguration() {}

    /**
     * Reads the HTTPS listener of {@code settings}.
     *
     * @param httpHost the host of the HTTP listener, which the HTTPS one binds when {@value #HTTPS_HOST} is not set
     * @return the listener, empty when the configuration gives no key material
     * @throws IllegalArgumentException when a key is unknown or invalid, a file cannot be read, a password is wrong,
     *         or a key is set that needs key material the configuration does not give
     */
    static Optional<Https> from(ChappeSettings settings, String httpHost) {
        InsecureRequests insecure = InsecureRequests.from(settings);
        boolean httpEnabled = insecure != InsecureRequests.DISABLED;
        TlsMaterial.checkKeys(settings, HTTPS_PREFIX, HTTPS_KEYS);
        Optional<TlsMaterial.Tls> material = TlsMaterial.read(settings, TLS_PREFIX);
        if (material.isEmpty()) {
            checkNothingNeedsKeyMaterial(settings, insecure);
            return Optional.empty();
        }
        TlsMaterial.Tls tls = material.get();
        String host = value(settings, HTTPS_HOST).orElse(httpHost);
        Hsts hsts = Hsts.read(settings, HSTS_PREFIX).orElse(null);
        return Optional.of(new Https(host, port(settings), tls.sslContext(), tls.clientAuth(), httpEnabled, hsts));
    }

    /**
     * Reads the TLS settings of each listener of {@code listeners}:
     * {@code listener.<name>.tls.*}, the keys of {@code tls.*} under the listener's own prefix,
     * and {@code listener.<name>.hsts.*}, those of {@code https.hsts.*}. A listener takes nothing
     * from {@code tls.*} nor {@code https.*}, which are the {@value ListenerSettings#HTTPS} listener's.
     *
     * @param listeners the listeners of the configuration
     * @return by listener name, those that speak TLS: the ones whose prefix gives key material
     * @throws IllegalArgumentException as {@link #ofListener}
     */
    static Map<String, Https> ofListeners(ChappeSettings settings, List<Placed> listeners) {
        Map<String, Https> tls = new LinkedHashMap<>();
        for (Placed listener : listeners) {
            ofListener(settings, listener).ifPresent(https -> tls.put(listener.name(), https));
        }
        return tls;
    }

    /**
     * Reads the TLS settings of one listener of the configuration.
     *
     * @return the listener over TLS, on its own host and port, empty when its prefix gives no key material
     * @throws IllegalArgumentException when a key is invalid, a file cannot be read, a password is wrong, a key of
     *         the prefix is set without key material, or the listener is {@value ListenerSettings#DEFAULT}, whose
     *         mounts go over TLS through the {@value ListenerSettings#HTTPS} listener, or an HSTS key is set for a
     *         listener that speaks plain HTTP
     */
    static Optional<Https> ofListener(ChappeSettings settings, Placed listener) {
        String prefix = LISTENER_PREFIX + listener.name() + ".tls.";
        String hstsPrefix = LISTENER_PREFIX + listener.name() + ".hsts.";
        // Read, not looked for among the names: a key of the environment would leave the listener in plain HTTP.
        List<String> set = TlsMaterial.keysSet(settings, prefix, TlsMaterial.KEYS);
        if (set.isEmpty()) {
            checkNoHsts(settings, listener, hstsPrefix);
            return Optional.empty();
        }
        if (ListenerSettings.DEFAULT.equals(listener.name())) {
            throw new IllegalArgumentException(TlsMaterial.named(settings, set) + " set, but the "
                    + ListenerSettings.DEFAULT
                    + " listener speaks plain HTTP: the " + ListenerSettings.HTTPS + " listener serves its mounts over"
                    + " TLS, " + new TlsMaterial(settings, TLS_PREFIX).keyMaterialHint());
        }
        Optional<TlsMaterial.Tls> tls = TlsMaterial.read(settings, prefix);
        if (tls.isEmpty()) {
            throw new IllegalArgumentException(TlsMaterial.named(settings, set) + " set, but no server certificate: "
                    + new TlsMaterial(settings, prefix).keyMaterialHint() + ", for the listener '" + listener.name()
                    + "' to speak TLS");
        }
        Hsts hsts = Hsts.read(settings, hstsPrefix).orElse(null);
        return Optional.of(new Https(
                listener.host(),
                listener.port(),
                tls.get().sslContext(),
                tls.get().clientAuth(),
                true,
                hsts));
    }

    /**
     * Fails when an HSTS key is set for a listener that speaks plain HTTP: a browser ignores the header there
     * (RFC 6797 section 7.2), so the key would do nothing.
     */
    private static void checkNoHsts(ChappeSettings settings, Placed listener, String hstsPrefix) {
        List<String> set = TlsMaterial.keysSet(settings, hstsPrefix, Hsts.KEYS);
        if (set.isEmpty()) {
            return;
        }
        String keys = TlsMaterial.named(settings, set);
        if (ListenerSettings.DEFAULT.equals(listener.name())) {
            throw new IllegalArgumentException(keys + " set, but the " + ListenerSettings.DEFAULT + " listener speaks"
                    + " plain HTTP, where HSTS is ignored: the " + ListenerSettings.HTTPS
                    + " listener serves its mounts"
                    + " over TLS, with " + settings.name(HSTS_PREFIX) + "*");
        }
        throw new IllegalArgumentException(keys + " set, but the listener '" + listener.name() + "' speaks plain"
                + " HTTP, where HSTS is ignored: "
                + new TlsMaterial(settings, LISTENER_PREFIX + listener.name() + ".tls.").keyMaterialHint()
                + ", for it to speak TLS");
    }

    /**
     * Without key material, fails when the configuration still asks for something of the HTTPS listener: a key of
     * its namespaces, or a plain HTTP listener that is absent or only redirects to it.
     */
    private static void checkNothingNeedsKeyMaterial(ChappeSettings settings, InsecureRequests insecure) {
        List<String> orphans = orphanKeys(settings);
        if (!orphans.isEmpty()) {
            throw new IllegalArgumentException(TlsMaterial.named(settings, orphans)
                    + " set, but no server certificate: " + new TlsMaterial(settings, TLS_PREFIX).keyMaterialHint()
                    + ", to start the HTTPS listener");
        }
        if (insecure != InsecureRequests.ENABLED) {
            throw new IllegalArgumentException(settings.name(INSECURE_REQUESTS) + "="
                    + insecure.name().toLowerCase(Locale.ROOT)
                    + (insecure == InsecureRequests.DISABLED ? " leaves no listener" : " has nowhere to redirect to")
                    + ": " + new TlsMaterial(settings, TLS_PREFIX).keyMaterialHint() + ", to start the HTTPS listener");
        }
    }

    /** The keys of the two namespaces that are set, which do nothing without key material. */
    private static List<String> orphanKeys(ChappeSettings settings) {
        TreeSet<String> set = new TreeSet<>(TlsMaterial.keysSet(settings, HTTPS_PREFIX, HTTPS_LISTENER_KEYS));
        set.addAll(TlsMaterial.keysSet(settings, HSTS_PREFIX, Hsts.KEYS));
        set.addAll(TlsMaterial.keysSet(settings, TLS_PREFIX, TlsMaterial.KEYS));
        return List.copyOf(set);
    }

    private static int port(ChappeSettings settings) {
        Optional<String> raw = value(settings, HTTPS_PORT);
        if (raw.isEmpty()) {
            return DEFAULT_PORT;
        }
        try {
            int port = Integer.parseInt(raw.get());
            if (port >= 0 && port <= 65_535) {
                return port;
            }
        } catch (NumberFormatException _) {
            // reported below
        }
        throw new IllegalArgumentException(
                settings.name(HTTPS_PORT) + " must be a port, 0 to 65535, got '" + raw.get() + "'");
    }

    /** The value of {@code key}, trimmed, empty when unset or blank. */
    private static Optional<String> value(ChappeSettings settings, String key) {
        return TlsMaterial.value(settings, key);
    }
}
