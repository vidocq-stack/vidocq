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
package io.vidocq.runtime.maven;

import io.vidocq.runtime.devservices.host.DevServicesSession;
import io.vidocq.runtime.devservices.spi.DevService;
import io.vidocq.runtime.devservices.spi.DevServiceContext;
import io.vidocq.runtime.maven.dev.ChildJvm;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code vidocq:run} hands to the JVM it forks, and what it does with its exit code.
 *
 * <p>The exit-code tests fork a real JVM, but not the application: {@code jdk.compiler}'s {@code javac}
 * entry point is a main class every JDK has, and it chooses its exit code from its arguments — {@code 0}
 * for {@code --version}, {@code 2} for an unknown option.
 */
class VidocqRunMojoTest {

    @Test
    void noDebugAgentByDefault() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setExtraJvmArgs("-Xmx512m");
        mojo.setDebugOptions(false, 5005, false);

        assertEquals(List.of("-Xmx512m"), mojo.debugJvmArgs());
    }

    /** Whoever reaches a JDWP agent can run any code in the child: by default only this machine can. */
    @Test
    void addsJdwpAgentOnTheLoopbackInterfaceWhenDebugEnabled() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setExtraJvmArgs("");
        mojo.setDebugOptions(true, 5005, false);

        assertEquals(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005"),
                mojo.debugJvmArgs());
    }

    @Test
    void honoursCustomPortAndSuspend() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setExtraJvmArgs("-Xmx256m -XX:+UseZGC");
        mojo.setDebugOptions(true, 18099, true);

        assertEquals(List.of("-Xmx256m", "-XX:+UseZGC",
                        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:18099"),
                mojo.debugJvmArgs());
    }

    /** {@code vidocq.run.debug.host} is the explicit opt-in to open the agent beyond this machine. */
    @Test
    void anExplicitHostIsPassedToTheAgentAsWritten() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setExtraJvmArgs("");
        mojo.setDebugOptions(true, 5005, false);

        mojo.setDebugHost("*");
        assertEquals(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005"),
                mojo.debugJvmArgs());
        mojo.setDebugHost("192.168.1.20");
        assertEquals(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=192.168.1.20:5005"),
                mojo.debugJvmArgs());
    }

    @Test
    void theAgentIsAnnouncedWithItsHostAndNoWarningOnLoopback() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        CapturingLog log = new CapturingLog();
        mojo.setLog(log);
        mojo.setDebugOptions(true, 5005, false);

        mojo.logDebugAgent();

        assertEquals(List.of("INFO Vidocq run: debug agent (JDWP) on port 5005, host 127.0.0.1 — attach any time"),
                log.lines);
    }

    @Test
    void aHostOpenToTheNetworkIsAWarning() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        CapturingLog log = new CapturingLog();
        mojo.setLog(log);
        mojo.setDebugOptions(true, 5005, false);
        mojo.setDebugHost("0.0.0.0");

        mojo.logDebugAgent();

        assertEquals(2, log.lines.size(), log.lines.toString());
        assertEquals("INFO Vidocq run: debug agent (JDWP) on port 5005, host 0.0.0.0 (every interface)"
                + " — attach any time", log.lines.get(0));
        String warning = log.lines.get(1);
        assertTrue(warning.startsWith(
                "WARN Vidocq run: vidocq.run.debug.host=0.0.0.0 makes the debugger reachable from the network"),
                warning);
        assertTrue(warning.contains("with no authentication: whoever connects to it, from this machine or any"
                + " other, can run any code in the application JVM"), warning);
    }

    /** {@code vidocq:run -Dvidocq.run.debug=true} beside a {@code vidocq:dev} that holds the default port. */
    @Test
    void aBusyDefaultDebugPortMovesTheAgentToAFreeOne() throws Exception {
        try (ServerSocket devSession = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int busy = devSession.getLocalPort();
            VidocqRunMojo mojo = new VidocqRunMojo();
            CapturingLog log = new CapturingLog();
            mojo.setLog(log);
            mojo.setExtraJvmArgs("");
            mojo.setDebugOptions(true, null, false);
            mojo.setDefaultDebugPort(busy);

            mojo.checkDebugPort();
            List<String> args = mojo.debugJvmArgs();
            mojo.logDebugAgent();

            String prefix = "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:";
            assertEquals(1, args.size(), args.toString());
            assertTrue(args.get(0).startsWith(prefix), args.toString());
            int moved = Integer.parseInt(args.get(0).substring(prefix.length()));
            assertNotEquals(busy, moved);
            assertEquals(List.of("WARN Vidocq run: The debug port " + busy + " is already in use on 127.0.0.1: the"
                            + " debug agent listens on 127.0.0.1:" + moved + " instead, attach the debugger there."
                            + " Choose its port with -Dvidocq.run.debug.port=<port>.",
                    "INFO Vidocq run: debug agent (JDWP) on port " + moved + ", host 127.0.0.1 — attach any time"),
                    log.lines);
        }
    }

    @Test
    void aBusyDebugPortTheUserSetFailsTheGoal() throws Exception {
        try (ServerSocket devSession = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int busy = devSession.getLocalPort();
            VidocqRunMojo mojo = new VidocqRunMojo();
            mojo.setDebugOptions(true, busy, false);

            MojoExecutionException failure = assertThrows(MojoExecutionException.class, mojo::checkDebugPort);

            assertTrue(failure.getMessage().startsWith("The debug port " + busy + " is already in use on 127.0.0.1,"
                    + " and vidocq.run.debug.port sets it"), failure.getMessage());
        }
    }

    /** {@code vidocq:run} has no agent by default: a busy port is then nobody's concern. */
    @Test
    void noPortCheckWithoutAnAgent() throws Exception {
        try (ServerSocket devSession = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            VidocqRunMojo mojo = new VidocqRunMojo();
            mojo.setExtraJvmArgs("");
            mojo.setDebugOptions(false, devSession.getLocalPort(), false);

            assertDoesNotThrow(mojo::checkDebugPort);
            assertEquals(List.of(), mojo.debugJvmArgs());
        }
    }

    /** Keeps the INFO and WARN lines, as {@code "LEVEL message"}. */
    private static final class CapturingLog extends SystemStreamLog {

        final List<String> lines = new ArrayList<>();

        @Override
        public void info(CharSequence content) {
            lines.add("INFO " + content);
        }

        @Override
        public void warn(CharSequence content) {
            lines.add("WARN " + content);
        }
    }

    @Test
    void applicationArgumentsAreSplitOnWhitespace() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setAppArgs("  --port 18091   --verbose ");

        assertEquals(List.of("--port", "18091", "--verbose"), mojo.debugAppArgs());

        mojo.setAppArgs("");
        assertEquals(List.of(), mojo.debugAppArgs());
    }

    /**
     * The application runs in another JVM, so a {@code -Dvidocq.*} of the Maven command line only reaches it
     * if the goal forwards it. Everything that configures the build stays in the Maven JVM.
     */
    @Test
    void onlyTheApplicationPropertiesOfTheCommandLineAreForwarded() {
        Properties userProperties = new Properties();
        userProperties.setProperty("vidocq.chappe.listener.default.port", "18092");
        userProperties.setProperty("vidocq.profile", "prod");
        userProperties.setProperty("vidocq.run.debug", "true");
        userProperties.setProperty("vidocq.idea.check", "strict");
        userProperties.setProperty("vidocq.dev.hotReload", "false");
        userProperties.setProperty("vidocq.mainClass", "com.example.Other");
        userProperties.setProperty("vidocq.jvmArgs", "-Xmx1g");
        // Settings of the split, which the goal makes: the application reads neither (Vidocq/vidocq#663).
        userProperties.setProperty("vidocq.app.layer", "classes");
        userProperties.setProperty("vidocq.app.layer.keep", "acme.*");
        userProperties.setProperty("maven.test.skip", "true");

        Map<String, String> forwarded = VidocqRunMojo.forwarded(userProperties);

        assertEquals(Map.of("vidocq.chappe.listener.default.port", "18092", "vidocq.profile", "prod"), forwarded);
    }

    /**
     * BUG-20261123-44: no setting of a goal of this plugin reaches the application, whichever goal it belongs to
     * ({@code vidocq.generate.*}, {@code vidocq.test.*}, {@code vidocq.doctor.*}, ...). {@code vidocq.profile} is the
     * one property of the plugin the application reads too: it picks the configuration profile.
     */
    @Test
    void noSettingOfThePluginIsForwarded() throws IOException {
        String xml = Files.readString(Path.of("target", "classes", "META-INF", "maven", "plugin.xml"));
        Properties userProperties = new Properties();
        Matcher m = Pattern.compile("\\$\\{(vidocq\\.[A-Za-z.]+)}").matcher(xml);
        while (m.find()) {
            userProperties.setProperty(m.group(1), "x");
        }
        assertTrue(userProperties.size() > 50, "the descriptor's settings were not read: " + userProperties);

        Map<String, String> forwarded = VidocqRunMojo.forwarded(userProperties);

        assertEquals(Map.of("vidocq.profile", "x"), forwarded);
    }

    @Test
    void systemPropertiesCarryTheDeclaredOnesFirst() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setExtraSystemProperties("vidocq.chappe.listener.default.port=18091, foo = bar ,broken");

        Map<String, String> properties = mojo.debugSystemProperties();

        assertEquals("18091", properties.get("vidocq.chappe.listener.default.port"));
        assertEquals("bar", properties.get("foo"));
        assertFalse(properties.containsKey("broken"), properties.toString());
        assertFalse(properties.containsKey("vidocq.profile"), "vidocq:run never forces a profile: " + properties);
    }

    /**
     * An explicit colour policy reaches the child even by the one route {@link VidocqRunMojo#forwarded} does
     * not see: {@code MAVEN_OPTS}, which sets the property on the Maven JVM without making it a user property.
     */
    @Test
    void anExplicitColourPolicyReachesTheChild() {
        String previous = System.getProperty(ConsoleColors.COLOR_KEY);
        try {
            System.setProperty(ConsoleColors.COLOR_KEY, "always");
            VidocqRunMojo mojo = new VidocqRunMojo();
            mojo.setExtraSystemProperties("");

            assertEquals("always", mojo.debugSystemProperties().get(ConsoleColors.COLOR_KEY));
        } finally {
            if (previous == null) {
                System.clearProperty(ConsoleColors.COLOR_KEY);
            } else {
                System.setProperty(ConsoleColors.COLOR_KEY, previous);
            }
        }
    }

    @Test
    void skipRunsNothing() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setSkip(true);

        // Nothing else is set: a goal that skipped must not read the project, let alone fork a JVM.
        assertDoesNotThrow(mojo::execute);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aZeroExitCodeIsASuccess(@TempDir Path tmp) {
        VidocqRunMojo mojo = newMojo();

        assertDoesNotThrow(() -> mojo.await(javac(tmp, "--version")));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aNonZeroExitCodeFailsTheBuild(@TempDir Path tmp) {
        VidocqRunMojo mojo = newMojo();

        MojoExecutionException failure = assertThrows(MojoExecutionException.class,
                () -> mojo.await(javac(tmp, "--no-such-option")));

        assertTrue(failure.getMessage().startsWith("Vidocq run: the application exited with code 2."),
                failure.getMessage());
    }

    /** Layer mode keeps the application classes off the module path: a module must not be on both. */
    @Test
    void theModulePathCarriesTheDependenciesAndTheAppPathTheProjectClasses(@TempDir Path tmp) {
        MavenProject project = project();
        Path classes = tmp.resolve("target/classes");

        assertEquals(List.of(), ApplicationLaunch.modulePath(project, tmp, classes, true, jar -> { }));
        assertEquals(List.of(classes), ApplicationLaunch.appPath(classes, true));
        assertEquals(List.of(classes), ApplicationLaunch.modulePath(project, tmp, classes, false, jar -> { }));
        assertEquals(List.of(), ApplicationLaunch.appPath(classes, false));
    }

    /** {@code vidocq:run} starts nothing by default: CI and scripts must never reach out for a container. */
    @Test
    void devServicesOffByDefault() throws Exception {
        VidocqRunMojo mojo = new VidocqRunMojo();

        assertFalse(mojo.devServicesEnabled(key -> Optional.empty()));
    }

    @Test
    void devServicesOnWithTheField() throws Exception {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setDevServices(true);

        assertTrue(mojo.devServicesEnabled(key -> Optional.empty()));
    }

    /** A {@code vidocq.dev.devServices} entry in the application's files (spec §5) decides when nothing else does. */
    @Test
    void devServicesFollowTheApplicationFileKeyInAnyCase() throws Exception {
        VidocqRunMojo mojo = new VidocqRunMojo();

        assertTrue(mojo.devServicesEnabled(devServicesInFiles("TRUE")));
        assertFalse(mojo.devServicesEnabled(devServicesInFiles("false")));
    }

    /** Spec §5, first match wins: {@code -Dvidocq.dev.devServices=false} turns off what the files turn on. */
    @Test
    void anExplicitFalseBeatsATrueInTheApplicationsFiles() throws Exception {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setDevServices(false);

        assertFalse(mojo.devServicesEnabled(devServicesInFiles("true")));
    }

    @Test
    void aValueThatIsNotABooleanFailsTheGoal() {
        VidocqRunMojo mojo = new VidocqRunMojo();

        MojoExecutionException e = assertThrows(MojoExecutionException.class,
                () -> mojo.devServicesEnabled(devServicesInFiles("${DEV}")));
        assertTrue(e.getMessage().contains("vidocq.dev.devServices"), e.getMessage());
    }

    static Function<String, Optional<String>> devServicesInFiles(String value) {
        return key -> "vidocq.dev.devServices".equals(key) ? Optional.of(value) : Optional.empty();
    }

    /**
     * Review Focus 4: dev services under {@code vidocq:run} with Ctrl+C must stop the containers exactly
     * once, with no exception from a second {@code close()}. The shutdown hook inside {@link
     * VidocqRunMojo#await} and {@code execute()}'s own {@code finally} block both call {@link
     * VidocqRunMojo#closeDevServices()} — whichever runs first must leave nothing for the other to close.
     */
    @Test
    void devServicesCloseExactlyOnce(@TempDir Path tmp) {
        VidocqRunMojo mojo = new VidocqRunMojo();
        DevServicesSession session = assertDoesNotThrow(
                () -> DevServicesSession.forTesting("vidocq:run", tmp, List.of(), System.getLogger("test")));
        mojo.setDevServicesSession(session);

        mojo.closeDevServices();

        assertDoesNotThrow(mojo::closeDevServices,
                "the shutdown hook and the execute() finally block may both try to close the session");
    }

    /**
     * Stronger than {@link #devServicesCloseExactlyOnce}: not just "at most once" but "stopped once" — the
     * second caller (whichever of the shutdown hook or {@code execute()}'s {@code finally} loses the race)
     * must not return until the winner's {@code close()} has actually finished stopping the provider,
     * never merely see the {@code AtomicReference} already cleared and return early while a container is
     * still being torn down. {@link VidocqRunMojo#closeDevServices()} is {@code synchronized} for exactly
     * this: the loser blocks on the same lock until the winner's call — including the provider's slow
     * {@code stop()} — fully returns.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void devServicesStopFullyCompletesBeforeEitherCallerReturns(@TempDir Path tmp) throws Exception {
        AtomicInteger stopCalls = new AtomicInteger();
        CountDownLatch stopStarted = new CountDownLatch(1);
        CountDownLatch stopMayEnd = new CountDownLatch(1);
        AtomicBoolean stopCompleted = new AtomicBoolean(false);
        DevService slow = new DevService() {
            @Override
            public String id() {
                return "slow";
            }

            @Override
            public boolean appliesWhen(DevServiceContext ctx) {
                return true;
            }

            @Override
            public Map<String, String> start(DevServiceContext ctx) {
                return Map.of();
            }

            @Override
            public void stop() {
                stopCalls.incrementAndGet();
                stopStarted.countDown();
                try {
                    // a slow container stop (Testcontainers/Ryuk): it ends when the test says so
                    stopMayEnd.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                stopCompleted.set(true);
            }
        };
        DevServicesSession session = DevServicesSession.forTesting("vidocq:run", tmp, List.of(slow),
                System.getLogger("test"));
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setDevServicesSession(session);

        AtomicBoolean secondCallerReturnedTooEarly = new AtomicBoolean(false);
        Thread first = new Thread(mojo::closeDevServices, "first-closer");
        first.start();
        assertTrue(stopStarted.await(5, TimeUnit.SECONDS), "stop() never started");

        Thread second = new Thread(() -> {
            mojo.closeDevServices(); // must block until the first call's stop() has fully returned
            if (!stopCompleted.get()) {
                secondCallerReturnedTooEarly.set(true);
            }
        }, "second-closer");
        second.start();
        TestThreads.awaitState(second, Thread.State.BLOCKED); // it waits for the first caller, or it has returned
        stopMayEnd.countDown();
        second.join(TimeUnit.SECONDS.toMillis(5));
        first.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse(secondCallerReturnedTooEarly.get(),
                "the second caller returned before the provider's stop() had actually finished");
        assertTrue(stopCompleted.get());
        assertEquals(1, stopCalls.get(), "stop() must run exactly once");
    }

    /**
     * A key the child already gets (a {@code -D}, a {@code vidocq.run.systemProperties} entry) keeps its value and
     * gets no {@code vidocq.dev.provided.*} marker: the child would otherwise present a hand-set password as the dev
     * service's. A key taken from the provider is marked.
     */
    @Test
    void theChildKeepsItsExplicitValuesAndOnlyTakenKeysAreMarked(@TempDir Path tmp) throws Exception {
        DevService pg = new DevService() {
            @Override
            public String id() {
                return "postgres";
            }

            @Override
            public boolean appliesWhen(DevServiceContext ctx) {
                return true;
            }

            @Override
            public Map<String, String> start(DevServiceContext ctx) {
                return Map.of("vidocq.pool.url", "jdbc:postgresql://localhost:5/x", "vidocq.pool.password", "pw");
            }

            @Override
            public void stop() {
                // no container behind this fake: nothing to stop
            }
        };
        Map<String, String> systemProperties = new LinkedHashMap<>();
        systemProperties.put("vidocq.pool.password", "hand-set");
        try (DevServicesSession session = DevServicesSession.forTesting("vidocq:run", tmp, List.of(pg),
                System.getLogger("test"))) {
            VidocqRunMojo.handTo(systemProperties, session);
        }

        assertEquals("hand-set", systemProperties.get("vidocq.pool.password"));
        assertFalse(systemProperties.containsKey("vidocq.dev.provided.vidocq.pool.password"));
        assertEquals("jdbc:postgresql://localhost:5/x", systemProperties.get("vidocq.pool.url"));
        assertEquals("postgres", systemProperties.get("vidocq.dev.provided.vidocq.pool.url"));
        assertTrue(systemProperties.containsKey("vidocq.devservices.state"));
    }

    private static VidocqRunMojo newMojo() {
        VidocqRunMojo mojo = new VidocqRunMojo();
        mojo.setGracePeriodMillis(5000);
        return mojo;
    }

    /** A child JVM that is a real JVM, and whose exit code the arguments choose. */
    private static ChildJvm javac(Path tmp, String argument) {
        return ChildJvm.of(
                new ChildJvm.Application(List.of(tmp), List.of(), "jdk.compiler", "com.sun.tools.javac.Main"),
                List.of(), Map.of(), tmp, List.of(argument));
    }

    private static MavenProject project() {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("app");
        model.setVersion("1.0");
        model.setBuild(new Build());
        return new MavenProject(model);
    }
}
