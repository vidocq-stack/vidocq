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
package io.vidocq.runtime.devservices.postgres;

import io.vidocq.runtime.devservices.spi.DevContainers;
import io.vidocq.runtime.devservices.spi.DevService;
import io.vidocq.runtime.devservices.spi.DevServiceContext;
import io.vidocq.runtime.devservices.spi.DevServiceState;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Starts ephemeral PostgreSQL containers for a {@code vidocq:dev} session and exposes their JDBC
 * coordinates as {@code vidocq.pool[.<name>].url|username|password} — exactly the keys the Mansart pool
 * extension consumes, so the application wires onto them with zero app-side glue.
 *
 * <p><b>Multi-datasource.</b> Besides the {@code @Default} pool, every name listed in
 * {@code vidocq.dev.postgres.datasources} (e.g. {@code analytics,audit}) gets its own container, published
 * under {@code vidocq.pool.<name>.*}. The list is explicit because the dev service <i>creates</i> the URLs
 * — it cannot derive which names the application wants. Each datasource is decided individually ({@link #decide}):
 * no container when its URL is given explicitly, so a developer pointing at their own database is never overridden,
 * nor when the application's file names another database; a container when the file names PostgreSQL, or names
 * nothing and the PostgreSQL driver is on the application's class path.</p>
 *
 * <p><b>Tunables</b> (all optional), per datasource via {@code vidocq.dev.postgres.<name>.} and globally via
 * {@code vidocq.dev.postgres.}: {@code image} (global default applies to every datasource), {@code db},
 * {@code username}, {@code password}, {@code port} (fixed host port — random when unset, for a stable
 * external connection across restarts), plus the shared {@code vidocq.dev.reuse},
 * {@code vidocq.dev.container-prefix} and {@code vidocq.dev.devServicesHost} ({@link DevContainers}).</p>
 */
public final class PostgresDevService implements DevService {

    private static final String DEFAULT_IMAGE    = "postgres:16-alpine";
    private static final String DEFAULT_DB       = "vidocq";
    private static final String DEFAULT_USERNAME = "vidocq";
    // The credential of a throwaway local container started by the dev service, documented and overridable:
    // it never protects anything outside the developer's machine.
    private static final String DEFAULT_PASSWORD = "vidocq"; // NOSONAR java:S2068 - dev-only container credential
    private static final String DEFAULT_NAME     = "default";
    /** The id of this dev service, also the name and label of its container. */
    private static final String ID = "postgres";
    private static final String POOL_PREFIX      = "vidocq.pool.";
    private static final String JDBC_PREFIX      = "jdbc:";

    /** On the application's class path, the sign that it talks to PostgreSQL when no URL says so (rule 4). */
    static final String DRIVER = "org.postgresql.Driver";

    /** The longest scheme a reason shows, {@code jdbc:} included. */
    private static final int MAX_SCHEME = 32;

    /** The port PostgreSQL listens on in its container. */
    static final int PORT = 5432;

    private final List<GenericContainer<?>> containers = new ArrayList<>();
    private final List<String> images = new ArrayList<>();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int order() {
        return 100;
    }

    /** Applies when at least one requested datasource (the {@code @Default} or a named one) still needs a container. */
    @Override
    public boolean appliesWhen(DevServiceContext ctx) {
        return !plan(ctx).isEmpty();
    }

    /**
     * Why no datasource gets a container: the reasons of the datasources that have one, in {@link #decide}'s order,
     * joined with {@code "; "}; {@code null} when every one was given explicitly.
     */
    @Override
    public String skipReason(DevServiceContext ctx) {
        List<String> reasons = new ArrayList<>();
        for (Decision decision : decide(ctx)) {
            if (decision.reason() != null) {
                reasons.add(decision.reason());
            }
        }
        return reasons.isEmpty() ? null : String.join("; ", reasons);
    }

    /**
     * A datasource with no URL and no driver gets no database at all, and the pool then fails the boot: the host
     * warns (BUG-20261031-06). A URL of another database, or the developer's own, is a choice, not a problem.
     */
    @Override
    public boolean skipNeedsAction(DevServiceContext ctx) {
        return decide(ctx).stream().anyMatch(Decision::noDriver);
    }

    @Override
    public Map<String, String> start(DevServiceContext ctx) {
        boolean reuse = reuse(ctx);
        for (String line : leftOut(ctx)) {
            ctx.log().log(System.Logger.Level.INFO, line);
        }
        Map<String, String> props = new LinkedHashMap<>();
        String dockerHost = null;
        for (DatasourcePlan ds : plan(ctx)) {
            if (dockerHost == null) {
                dockerHost = DockerClientFactory.instance().dockerHostIpAddress();
            }
            GenericContainer<?> c = container(ctx, ds, reuse, dockerHost);
            c.start();
            containers.add(c);
            images.add(ds.image());
            String url = jdbcUrl(c.getHost(), c.getMappedPort(PORT), ds.db());
            props.put(ds.poolPrefix() + "url", url);
            props.put(ds.poolPrefix() + "username", ds.username());
            props.put(ds.poolPrefix() + "password", ds.password());
            ctx.log().log(System.Logger.Level.INFO, "Postgres dev service '" + ds.name() + "' ready at " + url);
        }
        return props;
    }

    /**
     * The container of one datasource, not started: named and labelled by {@link DevContainers}, the datasource's
     * name as qualifier unless it is the {@code @Default} one. A plain {@link GenericContainer} configured as
     * Testcontainers' {@code PostgreSQLContainer} configures itself (its environment, {@code fsync=off}, its port, the
     * second "ready" line of the log): that class ships in a jar of its own whose package, also Testcontainers'
     * core's, would split between two modules once this one is a named module (Vidocq/vidocq#177).
     *
     * @param dockerHost where this machine reaches the Docker daemon's ports, for {@link DevContainers#host}
     */
    static PostgresContainer container(DevServiceContext ctx, DatasourcePlan ds, boolean reuse, String dockerHost) {
        String qualifier = DEFAULT_NAME.equals(ds.name()) ? null : ds.name();
        String reuseKey = reuse
                ? String.join("\n", ds.image(), ds.db(), ds.username(), ds.password(), String.valueOf(ds.fixedPort()))
                : null;
        String name = DevContainers.name(ctx, ID, qualifier, reuseKey);
        // Configured on the instance itself, not through the fluent chain: the caller owns (and stops) this very
        // container, which a chained expression would hide behind the builder's return values.
        PostgresContainer c = new PostgresContainer(DockerImageName.parse(ds.image()));
        c.withEnv("POSTGRES_DB", ds.db())
                .withEnv("POSTGRES_USER", ds.username())
                .withEnv("POSTGRES_PASSWORD", ds.password())
                .withCommand("postgres", "-c", "fsync=off") // NOSONAR java:S1192 - the server of the image, not the id
                .withExposedPorts(PORT)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2)
                        .withStartupTimeout(Duration.ofSeconds(60)))
                .withLabels(DevContainers.labels(ctx, ID))
                .withCreateContainerCmdModifier(cmd -> cmd.withName(name));
        // On the loopback unless the developer opens it; a fixed host port keeps an external tool's coordinates
        // across restarts.
        String port = ds.fixedPort() == null ? null : String.valueOf(ds.fixedPort());
        c.setPortBindings(List.of(DevContainers.portBinding(DevContainers.host(ctx, ID, dockerHost), port, PORT)));
        if (reuse) {
            c.withReuse(true);
        }
        return c;
    }

    /** The JDBC URL of a database at {@code host:port}, as Testcontainers' {@code PostgreSQLContainer} writes it. */
    static String jdbcUrl(String host, int port, String db) {
        return "jdbc:postgresql://" + host + ":" + port + "/" + db + "?loggerLevel=OFF";
    }

    @Override
    public void stop() {
        for (GenericContainer<?> c : containers) {
            try {
                c.stop();
            } catch (RuntimeException _) {
                // best-effort teardown — keep stopping the remaining containers
            }
        }
        containers.clear();
    }

    @Override
    public DevServiceState describe(Map<String, String> injected) {
        return describe(injected, images.isEmpty() ? DEFAULT_IMAGE : images.getFirst());
    }

    /** The state for what {@link #start} returned: one endpoint per datasource, from its JDBC URL's host and port. */
    static DevServiceState describe(Map<String, String> injected, String image) {
        Map<String, String> endpoints = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : injected.entrySet()) {
            String key = e.getKey();
            if (!key.startsWith(POOL_PREFIX) || !key.endsWith(".url")) {
                continue;
            }
            String name = key.equals("vidocq.pool.url")
                    ? DEFAULT_NAME
                    : key.substring(POOL_PREFIX.length(), key.length() - ".url".length());
            URI uri = URI.create(e.getValue().substring(JDBC_PREFIX.length()));
            endpoints.put(name, uri.getHost() + ":" + uri.getPort());
        }
        return new DevServiceState(ID, image, endpoints, List.copyOf(injected.keySet()));
    }

    // ---- planning (pure; unit-testable without Docker) ----

    /** A datasource to provision: its name, the {@code vidocq.pool[.<name>].} key prefix, image and credentials. */
    record DatasourcePlan(String name, String poolPrefix, String image, String db,
                          String username, String password, Integer fixedPort) {
    }

    /**
     * What the rule decided for one datasource: a plan to provision, or none — with the reason, or {@code null}
     * when its URL was given explicitly; {@code noDriver} when it has neither a URL nor the driver (rule 4).
     */
    record Decision(String name, DatasourcePlan plan, String reason, boolean noDriver) {

        Decision(String name, DatasourcePlan plan, String reason) {
            this(name, plan, reason, false);
        }
    }

    /** The datasources this provider must create: those of {@link #decide} that have a plan, in its order. */
    static List<DatasourcePlan> plan(DevServiceContext ctx) {
        List<DatasourcePlan> out = new ArrayList<>();
        for (Decision decision : decide(ctx)) {
            if (decision.plan() != null) {
                out.add(decision.plan());
            }
        }
        return out;
    }

    /**
     * The rule (spec 2026-09-29-devservice-postgres-kind §2) for the {@code @Default} datasource
     * ({@code vidocq.pool.url}), then for every name of {@code vidocq.dev.postgres.datasources}
     * ({@code vidocq.pool.<name>.url}; names are single-segment, blank and dotted entries are ignored):
     * <ol>
     *   <li>the URL is given explicitly ({@link DevServiceContext#property}): no container, no reason;</li>
     *   <li>the application's file gives a {@code jdbc:} URL that is not {@code jdbc:postgresql:} (any case): no
     *       container, the reason naming the key and the URL's {@link #scheme} only;</li>
     *   <li>the file gives a {@code jdbc:postgresql:} URL, the production one, or a wrapper driver's
     *       {@code jdbc:<name>:postgresql:} ({@link #isPostgres}): a container, whose URL replaces it under the dev
     *       host;</li>
     *   <li>no URL, or a value that is not a readable {@code jdbc:} URL (one holding {@code ${…}}, or with no name
     *       after {@code jdbc:}): a container only when
     *       {@value #DRIVER} is on the application's class path.</li>
     * </ol>
     */
    static List<Decision> decide(DevServiceContext ctx) {
        List<Decision> out = new ArrayList<>();
        out.add(decide(ctx, DEFAULT_NAME, POOL_PREFIX, "vidocq.dev.postgres."));
        for (String name : parseNames(ctx.property("vidocq.dev.postgres.datasources").orElse(""))) {
            out.add(decide(ctx, name, POOL_PREFIX + name + ".", "vidocq.dev.postgres." + name + "."));
        }
        return out;
    }

    private static Decision decide(DevServiceContext ctx, String name, String poolPrefix, String devPrefix) {
        String urlKey = poolPrefix + "url";
        if (ctx.property(urlKey).isPresent()) {
            return new Decision(name, null, null); // rule 1: the developer's own database
        }
        String fileUrl = ctx.applicationProperty(urlKey).map(String::strip).orElse("");
        // A placeholder (${...}) or a scheme with no name is no URL the dev host can read: rule 4 (#166).
        boolean readable = startsWithIgnoringCase(fileUrl, JDBC_PREFIX) && !fileUrl.contains("${")
                && scheme(fileUrl).length() > JDBC_PREFIX.length();
        if (readable) {
            if (!isPostgres(fileUrl)) {
                return new Decision(name, null, urlKey + " is " + scheme(fileUrl) + ", not PostgreSQL");
            }
            return new Decision(name, specFor(ctx, name, poolPrefix, devPrefix), null);
        }
        if (!ctx.onApplicationClasspath(DRIVER)) {
            return new Decision(name, null,
                    "no " + urlKey + " and no PostgreSQL driver (" + DRIVER + ") on the class path", true);
        }
        return new Decision(name, specFor(ctx, name, poolPrefix, devPrefix), null);
    }

    /**
     * When at least one datasource gets a container, one line for each that does not and says why — which
     * {@link #skipReason} does not cover, being asked only when nothing starts. Logged once, at {@link #start}.
     */
    static List<String> leftOut(DevServiceContext ctx) {
        List<Decision> decisions = decide(ctx);
        if (decisions.stream().noneMatch(decision -> decision.plan() != null)) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (Decision decision : decisions) {
            if (decision.plan() == null && decision.reason() != null) {
                lines.add("Postgres dev service: datasource '" + decision.name() + "' not started: "
                        + decision.reason());
            }
        }
        return lines;
    }

    /**
     * {@code jdbc:} and the name after it, never more: the run of ASCII letters, digits, {@code -} and {@code _}
     * after {@code jdbc:}, so it stops at the second {@code :} and before any host, user or password, and at most
     * {@value #MAX_SCHEME} characters. As written, case included: {@code JDBC:H2}.
     */
    static String scheme(String url) {
        int end = JDBC_PREFIX.length();
        int max = Math.min(url.length(), MAX_SCHEME);
        while (end < max && isNameCharacter(url.charAt(end))) {
            end++;
        }
        return url.substring(0, end);
    }

    private static boolean isNameCharacter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    /**
     * {@code jdbc:postgresql:…}, or a wrapper driver in front of it, {@code jdbc:<name>:postgresql:…} (tracing,
     * logging or cloud drivers such as {@code jdbc:otel:}, {@code jdbc:p6spy:}, {@code jdbc:aws-wrapper:}) — any case.
     * Not Testcontainers' {@code jdbc:tc:postgresql:}, which starts a container of its own.
     */
    private static boolean isPostgres(String url) {
        if (startsWithIgnoringCase(url, "jdbc:postgresql:")) {
            return true;
        }
        String scheme = scheme(url);
        return scheme.length() > JDBC_PREFIX.length() && !scheme.equalsIgnoreCase("jdbc:tc")
                && url.length() > scheme.length() && url.charAt(scheme.length()) == ':'
                && url.regionMatches(true, scheme.length() + 1, "postgresql:", 0, "postgresql:".length());
    }

    private static boolean startsWithIgnoringCase(String text, String prefix) {
        return text.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static DatasourcePlan specFor(DevServiceContext ctx, String name, String poolPrefix, String devPrefix) {
        String image = ctx.property(devPrefix + "image")
                .or(() -> ctx.property("vidocq.dev.postgres.image"))
                .orElse(DEFAULT_IMAGE);
        String db = ctx.property(devPrefix + "db")
                .orElse(DEFAULT_NAME.equals(name) ? DEFAULT_DB : name);
        String username = ctx.property(devPrefix + "username").orElse(DEFAULT_USERNAME);
        String password = ctx.property(devPrefix + "password").orElse(DEFAULT_PASSWORD);
        Integer fixedPort = parsePort(ctx, devPrefix + "port");
        return new DatasourcePlan(name, poolPrefix, image, db, username, password, fixedPort);
    }

    /**
     * Parses a fixed-port property, naming the offending key and value instead of a bare
     * {@code NumberFormatException}.
     */
    private static Integer parsePort(DevServiceContext ctx, String key) {
        return ctx.property(key)
                .map(text -> {
                    try {
                        return Integer.valueOf(text.trim());
                    } catch (NumberFormatException notANumber) {
                        throw new IllegalArgumentException(
                                key + " is not a number: '" + text + "'", notANumber);
                    }
                })
                .orElse(null);
    }

    private static List<String> parseNames(String csv) {
        Set<String> names = new LinkedHashSet<>();
        for (String raw : csv.split(",", -1)) {
            String n = raw.trim();
            if (!n.isEmpty() && n.indexOf('.') < 0) {
                names.add(n);
            }
        }
        return new ArrayList<>(names);
    }

    private static boolean reuse(DevServiceContext ctx) {
        return ctx.property("vidocq.dev.reuse").map(Boolean::parseBoolean).orElse(false);
    }

    /** A {@link GenericContainer} of its own type, as its fluent methods return it. */
    static final class PostgresContainer extends GenericContainer<PostgresContainer> {
        PostgresContainer(DockerImageName image) {
            super(image);
        }
    }
}
