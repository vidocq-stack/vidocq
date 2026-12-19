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
package io.vidocq.runtime.devservices.spi;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The Docker name and labels of a container a {@link DevService} starts, so {@code docker ps} tells which ones are
 * Vidocq's and whose: {@code <prefix><application>-<service>[-<qualifier>]-<suffix>}, such as
 * {@code vidocq-dev-mcp-tasks-server-postgres-3f9a2c01}.
 *
 * <p>The prefix is {@code vidocq.dev.container-prefix}, {@code vidocq-dev-} by default; the application is the name
 * of the project base directory. A Docker name is unique on the machine, so the suffix keeps two applications, two
 * datasources, or a {@code vidocq:dev} session and the tests of the same project apart: random for a container that
 * is not reused, and for a reused one ({@code vidocq.dev.reuse}) a digest of the application's path, the service, the
 * qualifier and its configuration — Testcontainers finds a reused container by a hash that covers its name, so the
 * name must stay the same while the configuration does, and change with it.</p>
 *
 * <p>It also says where a container's ports are published on this machine: {@link #host} and {@link #portBinding}.
 * A dev service container holds data and credentials anybody can read in its documentation, so its ports answer
 * the loopback interface only, {@link #DEFAULT_HOST}, unless {@link #HOST_PROPERTY} chooses another interface, which
 * {@link #host} warns about, as {@code vidocq.dev.debugHost} does for the debug agent, or the Docker daemon runs on
 * another machine, whose loopback this one cannot reach.</p>
 */
public final class DevContainers {

    /** The property that replaces {@link #DEFAULT_PREFIX}. */
    public static final String PREFIX_PROPERTY = "vidocq.dev.container-prefix";

    /** The prefix of every name unless {@link #PREFIX_PROPERTY} says otherwise. */
    public static final String DEFAULT_PREFIX = "vidocq-dev-";

    /** The property that replaces {@link #DEFAULT_HOST}: the IPv4 address the containers' ports are published on. */
    public static final String HOST_PROPERTY = "vidocq.dev.devServicesHost";

    /** The interface the containers' ports are published on unless {@link #HOST_PROPERTY} says otherwise. */
    public static final String DEFAULT_HOST = "127.0.0.1";

    /** Every interface of the daemon's machine: Docker's default, for a daemon that does not run on this machine. */
    public static final String EVERY_INTERFACE = "0.0.0.0";

    /** What Docker accepts as a container name. */
    private static final Pattern DOCKER_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]*");

    /** Four decimal numbers separated by dots: the only host Docker's port binding syntax takes here. */
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** Draws the suffix of a container that is not reused: from a generator other processes cannot predict. */
    private static final SecureRandom SUFFIXES = new SecureRandom();

    private DevContainers() {
    }

    /**
     * The name of a container.
     *
     * @param ctx       the context of the provider starting it
     * @param service   the provider's {@link DevService#id() id}, such as {@code postgres}
     * @param qualifier what tells two containers of one provider apart, such as a datasource name; {@code null} or
     *                  blank for none
     * @param reuseKey  for a reused container, everything its configuration holds, such as its image and database;
     *                  {@code null} when it is not reused
     * @return the name
     * @throws IllegalArgumentException when {@link #PREFIX_PROPERTY} is not the start of a Docker name
     */
    public static String name(DevServiceContext ctx, String service, String qualifier, String reuseKey) {
        String prefix = ctx.property(PREFIX_PROPERTY).orElse(DEFAULT_PREFIX).strip();
        if (!DOCKER_NAME.matcher(prefix).matches()) {
            throw new IllegalArgumentException(PREFIX_PROPERTY + " \"" + prefix + "\" cannot start a Docker container"
                    + " name: it takes letters, digits, '_', '.' and '-', and starts with a letter or a digit.");
        }
        StringBuilder name = new StringBuilder(prefix).append(application(ctx)).append('-').append(part(service));
        if (qualifier != null && !qualifier.isBlank()) {
            name.append('-').append(part(qualifier));
        }
        return name.append('-').append(suffix(ctx, service, qualifier, reuseKey)).toString();
    }

    /**
     * The labels of a container: {@code io.vidocq.dev=true}, so {@code docker ps --filter label=io.vidocq.dev} lists
     * every one of them, {@code io.vidocq.dev.app} and {@code io.vidocq.dev.service}.
     *
     * @param ctx     the context of the provider starting it
     * @param service the provider's {@link DevService#id() id}
     * @return the labels, in that order
     */
    public static Map<String, String> labels(DevServiceContext ctx, String service) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("io.vidocq.dev", "true");
        labels.put("io.vidocq.dev.app", application(ctx));
        labels.put("io.vidocq.dev.service", service);
        return labels;
    }

    /**
     * The interface a container's ports are published on: {@link #HOST_PROPERTY}, else {@link #DEFAULT_HOST} when the
     * Docker daemon runs on this machine. Any address that is not a loopback one makes the container reachable from
     * the network, which this logs as a warning, once for each container: {@code 0.0.0.0} opens it on every interface.
     *
     * <p>A daemon elsewhere, on another machine ({@code DOCKER_HOST=tcp://…}) or on the host of the container the
     * build runs in (a CI job that shares the host's Docker socket), would publish a loopback port on its own
     * loopback, where neither this machine nor Testcontainers' wait strategies reach it. Without
     * {@link #HOST_PROPERTY}, the ports then keep Docker's default, {@link #EVERY_INTERFACE} of the daemon's machine,
     * which this logs at {@code INFO}.</p>
     *
     * @param ctx        the context of the provider starting the container
     * @param service    the provider's {@link DevService#id() id}, named by the warning
     * @param dockerHost where this machine reaches the containers' ports, as Testcontainers gives it
     *                   ({@code DockerClientFactory.instance().dockerHostIpAddress()}): {@code localhost} for a daemon
     *                   on a socket of this machine
     * @return the IPv4 address, in its canonical form: {@code 127.0.0.1} for {@code 127.0.0.01}
     * @throws IllegalArgumentException when {@link #HOST_PROPERTY} is not an IPv4 address
     */
    public static String host(DevServiceContext ctx, String service, String dockerHost) {
        if (configuredHost(ctx).isEmpty() && !onThisMachine(dockerHost)) {
            ctx.log().log(System.Logger.Level.INFO, "The Docker daemon of the " + service + " dev service is reached"
                    + " at " + dockerHost.strip() + ", not on this machine: its container publishes its ports on every"
                    + " interface of the daemon's machine, as Docker does by default, since a loopback port there is"
                    + " out of this machine's reach. Set " + HOST_PROPERTY + " to one address of that machine to"
                    + " narrow them.");
            return EVERY_INTERFACE;
        }
        String host = hostSetting(ctx);
        InetAddress address = IPV4.matcher(host).matches() ? literal(host) : null;
        if (address == null) {
            throw new IllegalArgumentException(HOST_PROPERTY + " \"" + host + "\" is not an IPv4 address: it takes"
                    + " the address of an interface of this machine, " + DEFAULT_HOST + " by default, or 0.0.0.0"
                    + " for every interface.");
        }
        if (!address.isLoopbackAddress()) {
            ctx.log().log(System.Logger.Level.WARNING, HOST_PROPERTY + "=" + host + " makes the " + service
                    + " dev service reachable from the network: its container publishes its ports on "
                    + (address.isAnyLocalAddress() ? "every interface" : "that interface") + ", and whoever reaches"
                    + " them reaches its data, with credentials its documentation gives. Leave " + HOST_PROPERTY
                    + " at its default, " + DEFAULT_HOST + ", unless every machine that can reach this one is"
                    + " trusted.");
        }
        return address.getHostAddress();
    }

    /**
     * A port binding as Testcontainers' {@code setPortBindings} takes it: {@code host:hostPort:containerPort}, or
     * {@code host::containerPort} for a free port of the host.
     *
     * @param host          the interface, from {@link #host}
     * @param hostPort      the port of this machine; {@code null} or blank for a free one
     * @param containerPort the port in the container
     * @return the binding
     */
    public static String portBinding(String host, String hostPort, int containerPort) {
        String port = hostPort == null ? "" : hostPort.strip();
        return host + ":" + port + ":" + containerPort;
    }

    /** {@link #HOST_PROPERTY} as written, without its surrounding blanks, or {@link #DEFAULT_HOST}. */
    private static String hostSetting(DevServiceContext ctx) {
        return configuredHost(ctx).orElse(DEFAULT_HOST);
    }

    /** {@link #HOST_PROPERTY} as written, without its surrounding blanks, when it is set. */
    private static Optional<String> configuredHost(DevServiceContext ctx) {
        return ctx.property(HOST_PROPERTY).map(String::strip).filter(h -> !h.isEmpty());
    }

    /**
     * Whether the daemon publishes its ports on this machine: {@code localhost}, a loopback address, or nothing known.
     * A host name other than {@code localhost} is not resolved: it names another machine.
     */
    private static boolean onThisMachine(String dockerHost) {
        String host = dockerHost == null ? "" : dockerHost.strip();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.isEmpty() || "localhost".equalsIgnoreCase(host)) {
            return true;
        }
        if (!IPV4.matcher(host).matches() && host.indexOf(':') < 0) {
            return false;
        }
        InetAddress address = literal(host);
        return address != null && address.isLoopbackAddress();
    }

    /** The address of a dotted quad, or {@code null} when a number is out of range. */
    private static InetAddress literal(String host) {
        try {
            return InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static String application(DevServiceContext ctx) {
        Path directory = absolute(ctx).getFileName();
        return directory == null ? "app" : part(directory.toString());
    }

    private static Path absolute(DevServiceContext ctx) {
        return ctx.basedir().toAbsolutePath().normalize();
    }

    /** Lower case, every run of what Docker refuses as one {@code -}, no {@code -} at either end. */
    private static String part(String text) {
        String part = trim(text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]+", "-"));
        return part.isEmpty() ? "x" : part;
    }

    /** {@code text} without its leading {@code -}, {@code _} and {@code .}, nor its trailing {@code -}. */
    private static String trim(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && "-_.".indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && text.charAt(end - 1) == '-') {
            end--;
        }
        return text.substring(start, end);
    }

    private static String suffix(DevServiceContext ctx, String service, String qualifier, String reuseKey) {
        if (reuseKey == null) {
            return HexFormat.of().toHexDigits(SUFFIXES.nextInt());
        }
        // The interface is part of the configuration: Testcontainers' hash covers the port bindings.
        String identity = absolute(ctx) + "\n" + service + "\n" + (qualifier == null ? "" : qualifier) + "\n" + reuseKey
                + "\n" + hostSetting(ctx);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JVM", e);
        }
    }
}
