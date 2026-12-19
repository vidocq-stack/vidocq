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

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DevContainersTest {

    private static DevServiceContext context(Path basedir, Map<String, String> properties) {
        return context(basedir, properties, System.getLogger("test"));
    }

    private static DevServiceContext context(Path basedir, Map<String, String> properties, System.Logger log) {
        return new DevServiceContext() {
            @Override public Optional<String> property(String key) { return Optional.ofNullable(properties.get(key)); }
            @Override public Map<String, String> properties() { return properties; }
            @Override public Path basedir() { return basedir; }
            @Override public Path resolve(String relative) { return basedir.resolve(relative); }
            @Override public System.Logger log() { return log; }
        };
    }

    /** A logger that keeps what it is given, {@code LEVEL message}. */
    private static final class Recorder implements System.Logger {
        final List<String> lines = new ArrayList<>();

        @Override public String getName() { return "recorder"; }
        @Override public boolean isLoggable(Level level) { return true; }
        @Override public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            lines.add(level + " " + msg);
        }
        @Override public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            lines.add(level + " " + format);
        }
    }

    private static DevServiceContext host(String value, Recorder log) {
        return context(Path.of("/work/shop"), Map.of(DevContainers.HOST_PROPERTY, value), log);
    }

    private static final DevServiceContext APP = context(Path.of("/work/mcp-tasks-server"), Map.of());

    /** What Testcontainers gives as the Docker host when the daemon answers a socket of this machine. */
    private static final String LOCAL_DAEMON = "localhost";

    @Test
    void aNameStartsWithVidocqDevThenTheApplicationAndTheService() {
        String name = DevContainers.name(APP, "postgres", null, null);

        assertTrue(name.matches("vidocq-dev-mcp-tasks-server-postgres-[0-9a-f]{8}"), name);
    }

    @Test
    void theQualifierComesAfterTheService() {
        String name = DevContainers.name(APP, "postgres", "analytics", null);

        assertTrue(name.matches("vidocq-dev-mcp-tasks-server-postgres-analytics-[0-9a-f]{8}"), name);
    }

    @Test
    void thePrefixIsAProperty() {
        DevServiceContext ctx = context(Path.of("/work/shop"), Map.of("vidocq.dev.container-prefix", "acme-"));

        assertTrue(DevContainers.name(ctx, "keycloak", null, null).matches("acme-shop-keycloak-[0-9a-f]{8}"));
    }

    @Test
    void aContainerThatIsNotReusedGetsANewNameEachTime() {
        assertNotEquals(DevContainers.name(APP, "postgres", null, null), DevContainers.name(APP, "postgres", null, null));
    }

    @Test
    void aReusedContainerKeepsItsNameAsLongAsItsConfigurationStays() {
        assertEquals(DevContainers.name(APP, "postgres", null, "postgres:16|vidocq"),
                DevContainers.name(APP, "postgres", null, "postgres:16|vidocq"));
    }

    @Test
    void aReusedContainerChangesNameWithItsConfigurationOrItsApplication() {
        String name = DevContainers.name(APP, "postgres", null, "postgres:16|vidocq");

        assertNotEquals(name, DevContainers.name(APP, "postgres", null, "postgres:17|vidocq"));
        DevServiceContext twin = context(Path.of("/elsewhere/mcp-tasks-server"), Map.of());
        assertNotEquals(name, DevContainers.name(twin, "postgres", null, "postgres:16|vidocq"));
    }

    @Test
    void whatDockerRefusesInANameBecomesADash() {
        DevServiceContext ctx = context(Path.of("/work/My App (v2)"), Map.of());

        assertTrue(DevContainers.name(ctx, "postgres", "Orders DB", null)
                .matches("vidocq-dev-my-app-v2-postgres-orders-db-[0-9a-f]{8}"));
    }

    @Test
    void aRelativeBasedirIsNamedAfterItsDirectory() {
        DevServiceContext ctx = context(Path.of("."), Map.of());
        String directory = Path.of("").toAbsolutePath().getFileName().toString().toLowerCase(Locale.ROOT);

        assertTrue(DevContainers.name(ctx, "postgres", null, null).contains(directory.replaceAll("[^a-z0-9_.-]+", "-")));
    }

    @Test
    void aPrefixDockerWouldRefuseIsNamed() {
        DevServiceContext ctx = context(Path.of("/work/shop"), Map.of("vidocq.dev.container-prefix", "-bad/"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> DevContainers.name(ctx, "postgres", null, null));
        assertTrue(e.getMessage().contains("vidocq.dev.container-prefix"), e.getMessage());
    }

    @Test
    void theLabelsNameVidocqTheApplicationAndTheService() {
        assertEquals(Map.of("io.vidocq.dev", "true", "io.vidocq.dev.app", "mcp-tasks-server",
                "io.vidocq.dev.service", "postgres"), DevContainers.labels(APP, "postgres"));
    }

    // ---- the interface the ports are published on (BUG-20261219-41) ----

    @Test
    void thePortsArePublishedOnThisMachineOnlyByDefault() {
        Recorder log = new Recorder();
        String host = DevContainers.host(context(Path.of("/work/shop"), Map.of(), log), "postgres", LOCAL_DAEMON);

        assertEquals("127.0.0.1", host);
        assertEquals("127.0.0.1::5432", DevContainers.portBinding(host, null, 5432), "a free port of the loopback");
        assertEquals("127.0.0.1::5432", DevContainers.portBinding(host, " ", 5432));
        assertEquals("127.0.0.1:55432:5432", DevContainers.portBinding(host, " 55432 ", 5432), "a fixed one");
        assertEquals(List.of(), log.lines);
    }

    @Test
    void anotherLoopbackAddressSaysNothing() {
        Recorder log = new Recorder();

        assertEquals("127.0.0.2", DevContainers.host(host(" 127.0.0.2 ", log), "postgres", LOCAL_DAEMON));
        assertEquals(List.of(), log.lines);
    }

    @Test
    void theAddressIsGivenInItsCanonicalForm() {
        Recorder log = new Recorder();
        String host = DevContainers.host(host("127.0.0.01", log), "postgres", LOCAL_DAEMON);

        assertEquals("127.0.0.1", host);
        assertEquals("127.0.0.1::5432", DevContainers.portBinding(host, null, 5432));
        assertEquals(List.of(), log.lines);
    }

    @Test
    void everyInterfaceIsAnOptInThatWarns() {
        Recorder log = new Recorder();

        assertEquals("0.0.0.0", DevContainers.host(host("0.0.0.0", log), "keycloak", LOCAL_DAEMON));
        assertEquals(1, log.lines.size(), log.lines.toString());
        String warning = log.lines.getFirst();
        assertTrue(warning.startsWith("WARNING vidocq.dev.devServicesHost=0.0.0.0 "), warning);
        assertTrue(warning.contains("keycloak"), warning);
        assertTrue(warning.contains("every interface"), warning);
        assertTrue(warning.contains("127.0.0.1"), "names the default: " + warning);
    }

    @Test
    void oneInterfaceIsAnOptInThatWarnsToo() {
        Recorder log = new Recorder();

        assertEquals("192.168.1.20", DevContainers.host(host("192.168.1.20", log), "otel", LOCAL_DAEMON));
        assertEquals(1, log.lines.size(), log.lines.toString());
        assertTrue(log.lines.getFirst().contains("that interface"), log.lines.getFirst());
    }

    @Test
    void aHostThatIsNoIpv4AddressIsNamed() {
        for (String value : List.of("localhost", "::1", "300.1.1.1", "10.0.0", "1.2.3.4:80")) {
            DevServiceContext ctx = host(value, new Recorder());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> DevContainers.host(ctx, "postgres", LOCAL_DAEMON), value);
            assertTrue(e.getMessage().contains("vidocq.dev.devServicesHost"), e.getMessage());
            assertTrue(e.getMessage().contains(value), e.getMessage());
        }
    }

    @Test
    void aDaemonOnThisMachineGetsTheLoopback() {
        for (String daemon : List.of("localhost", "LOCALHOST", "127.0.0.1", "127.0.0.5", "::1", "[::1]", " ")) {
            Recorder log = new Recorder();

            assertEquals("127.0.0.1", DevContainers.host(context(Path.of("/work/shop"), Map.of(), log), "postgres",
                    daemon), daemon);
            assertEquals(List.of(), log.lines, daemon);
        }
    }

    /**
     * A daemon elsewhere, another machine or the host of the container the build runs in (a CI job), publishes a
     * loopback port on its own loopback, out of this machine's reach: the ports keep Docker's default, every
     * interface of the daemon's machine, and the log says so.
     */
    @Test
    void aDaemonElsewhereKeepsDockersDefaultAndSaysSo() {
        for (String daemon : List.of("172.17.0.1", "192.168.1.30", "docker.example.org", "fd00::1")) {
            Recorder log = new Recorder();

            assertEquals("0.0.0.0", DevContainers.host(context(Path.of("/work/shop"), Map.of(), log), "keycloak",
                    daemon), daemon);
            assertEquals(1, log.lines.size(), log.lines.toString());
            String notice = log.lines.getFirst();
            assertTrue(notice.startsWith("INFO "), notice);
            assertTrue(notice.contains("keycloak"), notice);
            assertTrue(notice.contains(daemon), "names the daemon: " + notice);
            assertTrue(notice.contains("every interface"), notice);
            assertTrue(notice.contains(DevContainers.HOST_PROPERTY), "names the key: " + notice);
        }
    }

    @Test
    void theDevelopersInterfaceWinsWhereverTheDaemonRuns() {
        Recorder log = new Recorder();

        assertEquals("127.0.0.1", DevContainers.host(host("127.0.0.1", log), "postgres", "172.17.0.1"));
        assertEquals(List.of(), log.lines);
        assertEquals("10.0.0.7", DevContainers.host(host("10.0.0.7", log), "postgres", "10.0.0.7"));
        assertEquals(1, log.lines.size(), log.lines.toString());
        assertTrue(log.lines.getFirst().startsWith("WARNING "), log.lines.getFirst());
    }

    @Test
    void aReusedContainerChangesNameWithTheInterface() {
        DevServiceContext everyInterface = context(Path.of("/work/mcp-tasks-server"),
                Map.of(DevContainers.HOST_PROPERTY, "0.0.0.0"));

        assertNotEquals(DevContainers.name(APP, "postgres", null, "postgres:16|vidocq"),
                DevContainers.name(everyInterface, "postgres", null, "postgres:16|vidocq"));
    }
}
