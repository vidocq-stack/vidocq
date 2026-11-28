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

import io.vidocq.chappe.api.ClientAuth;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.net.ssl.SSLContext;

/**
 * The TLS listeners of the configuration: the {@value ChappeListener#HTTPS} listener of {@code vidocq.https.*} and
 * {@code vidocq.tls.*}, and each listener of {@code vidocq.chappe.listeners} that has key material of its own under
 * {@code vidocq.chappe.listener.<name>.tls.*}. {@link TlsMaterial} reads the keys of either prefix.
 *
 * <p>The {@value ChappeListener#HTTPS} listener exists when the configuration gives the server's key material,
 * {@value #CERT} and {@value #KEY}, or {@value #KEY_STORE}. Every other key of the two namespaces needs that
 * material: set alone, it fails the start rather than doing nothing. The same holds under the prefix of a named
 * listener.
 */
final class TlsConfiguration {

    static final String HTTPS_PREFIX = "vidocq.https.";
    static final String TLS_PREFIX = "vidocq.tls.";
    static final String HTTPS_PORT = "vidocq.https.port";
    static final String HTTPS_HOST = "vidocq.https.host";
    static final String CERT = TLS_PREFIX + TlsMaterial.CERT;
    static final String KEY = TLS_PREFIX + TlsMaterial.KEY;
    static final String KEY_STORE = TLS_PREFIX + TlsMaterial.KEY_STORE;
    /** What the keys of a listener of {@code vidocq.chappe.listeners} start with, its name next. */
    static final String LISTENER_PREFIX = "vidocq.chappe.listener.";
    static final String INSECURE_REQUESTS = "vidocq.http.insecure-requests";

    /** The port of the HTTPS listener when {@value #HTTPS_PORT} is not set. */
    static final int DEFAULT_PORT = 8443;


    /**
     * The HTTPS listener to start.
     *
     * @param host        the address it binds
     * @param port        its port, {@code 0} for a free one
     * @param sslContext  the server's key material, and the trust material that checks a client certificate
     * @param clientAuth  whether a client is asked for a certificate
     * @param httpEnabled {@code false} when {@value #INSECURE_REQUESTS} is {@code disabled}: no plain HTTP listener
     */
    record Https(String host, int port, SSLContext sslContext, ClientAuth clientAuth, boolean httpEnabled) {}

    private TlsConfiguration() {}

    /**
     * Reads the HTTPS listener of {@code config}.
     *
     * @param httpHost the host of the HTTP listener, which the HTTPS one binds when {@value #HTTPS_HOST} is not set
     * @return the listener, empty when the configuration gives no key material
     * @throws IllegalArgumentException when a key is invalid, a file cannot be read, a password is wrong, or a key
     *         is set that needs key material the configuration does not give
     */
    static Optional<Https> from(VidocqConfig config, String httpHost) {
        boolean httpEnabled = httpEnabled(config);
        Optional<String> cert = value(config, CERT);
        Optional<String> key = value(config, KEY);
        Optional<String> keyStore = value(config, KEY_STORE);
        if (cert.isEmpty() && key.isEmpty() && keyStore.isEmpty()) {
            checkNothingNeedsKeyMaterial(config, httpEnabled);
            return Optional.empty();
        }
        TlsMaterial.Tls tls = TlsMaterial.read(config, TLS_PREFIX).orElseThrow();
        String host = value(config, HTTPS_HOST).orElse(httpHost);
        return Optional.of(new Https(host, port(config), tls.sslContext(), tls.clientAuth(), httpEnabled));
    }

    /**
     * Reads the TLS settings of each listener of {@code vidocq.chappe.listeners}:
     * {@code vidocq.chappe.listener.<name>.tls.*}, the keys of {@code vidocq.tls.*} under the listener's own prefix.
     * A listener takes nothing from {@code vidocq.tls.*}, which is the {@value ChappeListener#HTTPS} listener's.
     *
     * @param listeners the listeners of the configuration
     * @return by listener name, those that speak TLS: the ones whose prefix gives key material
     * @throws IllegalArgumentException as {@link #ofListener}
     */
    static Map<String, Https> ofListeners(VidocqConfig config, List<ChappeListener> listeners) {
        Map<String, Https> tls = new LinkedHashMap<>();
        for (ChappeListener listener : listeners) {
            ofListener(config, listener).ifPresent(https -> tls.put(listener.name(), https));
        }
        return tls;
    }

    /**
     * Reads the TLS settings of one listener of the configuration.
     *
     * @return the listener over TLS, on its own host and port, empty when its prefix gives no key material
     * @throws IllegalArgumentException when a key is invalid, a file cannot be read, a password is wrong, a key of
     *         the prefix is set without key material, or the listener is {@value ChappeListener#DEFAULT}, whose
     *         mounts go over TLS through the {@value ChappeListener#HTTPS} listener
     */
    static Optional<Https> ofListener(VidocqConfig config, ChappeListener listener) {
        String prefix = LISTENER_PREFIX + listener.name() + ".tls.";
        List<String> set = TlsMaterial.keysSet(config, prefix);
        if (set.isEmpty()) {
            return Optional.empty();
        }
        if (ChappeListener.DEFAULT.equals(listener.name())) {
            throw new IllegalArgumentException(String.join(", ", set) + " set, but the " + ChappeListener.DEFAULT
                    + " listener speaks plain HTTP: the " + ChappeListener.HTTPS + " listener serves its mounts over"
                    + " TLS, " + new TlsMaterial(config, TLS_PREFIX).keyMaterialHint());
        }
        Optional<TlsMaterial.Tls> tls = TlsMaterial.read(config, prefix);
        if (tls.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", set) + " set, but no server certificate: "
                    + new TlsMaterial(config, prefix).keyMaterialHint() + ", for the listener '" + listener.name()
                    + "' to speak TLS");
        }
        return Optional.of(new Https(listener.host(), listener.port(), tls.get().sslContext(), tls.get().clientAuth(),
                true));
    }

    /**
     * Without key material, fails when the configuration still asks for something of the HTTPS listener: a key of
     * its namespaces, or no plain HTTP listener.
     */
    private static void checkNothingNeedsKeyMaterial(VidocqConfig config, boolean httpEnabled) {
        List<String> orphans = orphanKeys(config);
        if (!orphans.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", orphans) + " set, but no server certificate: set "
                    + CERT + " and " + KEY + ", or " + KEY_STORE + ", to start the HTTPS listener");
        }
        if (!httpEnabled) {
            throw new IllegalArgumentException(INSECURE_REQUESTS + "=disabled leaves no listener: set " + CERT
                    + " and " + KEY + ", or " + KEY_STORE + ", to start the HTTPS listener");
        }
    }

    /** The keys of the two namespaces that are set, which do nothing without key material. */
    private static List<String> orphanKeys(VidocqConfig config) {
        List<String> set = new ArrayList<>();
        for (String name : config.getPropertyNames()) {
            if ((name.startsWith(HTTPS_PREFIX) || name.startsWith(TLS_PREFIX)) && value(config, name).isPresent()) {
                set.add(name);
            }
        }
        set.sort(null);
        return set;
    }

    private static boolean httpEnabled(VidocqConfig config) {
        return switch (value(config, INSECURE_REQUESTS).orElse("enabled").toLowerCase(Locale.ROOT)) {
            case "enabled" -> true;
            case "disabled" -> false;
            default -> throw new IllegalArgumentException(INSECURE_REQUESTS + " is one of enabled, disabled, got '"
                    + value(config, INSECURE_REQUESTS).orElseThrow() + "'");
        };
    }

    private static int port(VidocqConfig config) {
        Optional<String> raw = value(config, HTTPS_PORT);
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
        throw new IllegalArgumentException(HTTPS_PORT + " must be a port, 0 to 65535, got '" + raw.get() + "'");
    }

    /** The value of {@code key}, trimmed, empty when unset or blank. */
    private static Optional<String> value(VidocqConfig config, String key) {
        return TlsMaterial.value(config, key);
    }
}
